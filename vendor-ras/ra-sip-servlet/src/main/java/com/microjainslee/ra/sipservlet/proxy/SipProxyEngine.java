/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.proxy;

import com.microjainslee.ra.sipservlet.SipRaConfig;
import com.microjainslee.ra.sipservlet.command.SendProxyRequest;
import com.microjainslee.ra.sipservlet.transport.SipTransport;

import gov.nist.javax.sip.address.AddressFactoryImpl;
import gov.nist.javax.sip.header.HeaderFactoryImpl;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.message.SIPRequest;
import gov.nist.javax.sip.message.SIPResponse;
import gov.nist.javax.sip.parser.StringMsgParser;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.sip.address.SipURI;
import javax.sip.address.URI;
import javax.sip.header.MaxForwardsHeader;
import javax.sip.header.RecordRouteHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * RFC 3261 §16 minimal stateful-proxy slice (single next-hop target).
 *
 * <p>This engine is deliberately distinct from {@code DialogRegistry} / B2BUA
 * leg state: a forwarded request keeps the originator's Call-ID, From/To tags
 * and Contact, and the proxy only adds its own Via (with a fresh branch,
 * §16.6 item 8) and decrements Max-Forwards (§16.6 item 3). No dialog is
 * created and no tag is rewritten. Proxy transaction state (branch
 * correlation) lives here, keyed by branch, never by dialog identifier.</p>
 *
 * <p>The caller (proxy core, §16.2) has already done §16.4 route
 * preprocessing and §16.5 target determination; this engine performs §16.3
 * validation, §16.6 forwarding and §16.7 response Via-stripping, and §16.10
 * CANCEL forwarding for the single next-hop {@code targetUri} it is given.</p>
 *
 * <p>Not implemented (documented in the report, never silently approximated):
 * forking and 6xx aggregation (§16.6 multi-target / §16.7 item 5-6), client
 * transaction retransmission and Timer C (§16.6 items 10-11 / §16.8), strict
 * router rewrite (§16.6 item 6) and own-Route removal (§16.4).</p>
 */
public final class SipProxyEngine {

    private static final Logger LOG = LogManager.getLogger(SipProxyEngine.class);

    /** Response / transaction linger: 32 s, matching the server-transaction Timer J/H. */
    public static final long LINGER_MILLIS = 32_000L;

    private final SipRaConfig config;
    private final Map<String, SipTransport> transports;
    private final HeaderFactoryImpl headerFactory = new HeaderFactoryImpl();
    private final AddressFactoryImpl addressFactory = new AddressFactoryImpl();

    /** Branch values this proxy has inserted (loop detection, §16.3 item 4) → emit time. */
    private final Map<String, Long> emittedBranches = new ConcurrentHashMap<>();
    /** Proxy transactions keyed by the received request's top Via branch (CANCEL match, §16.10). */
    private final Map<String, ProxyTransaction> byUpstream = new ConcurrentHashMap<>();
    /** Proxy transactions keyed by the branch we inserted (response Via-strip, §16.7 item 3). */
    private final Map<String, ProxyTransaction> byDownstream = new ConcurrentHashMap<>();

    public SipProxyEngine(SipRaConfig config, Map<String, SipTransport> transports) {
        this.config = config;
        this.transports = transports;
    }

    /** Outcome of {@link #forward(SendProxyRequest)}. */
    public record Result(boolean forwarded, int status, String reason) {
        public static Result ok() {
            return new Result(true, 0, null);
        }

        public static Result rejected(int status, String reason) {
            return new Result(false, status, reason);
        }
    }

    private static final class ProxyTransaction {
        final String callId;
        final String upstreamBranch;    // received request's top Via branch
        final String downstreamBranch;  // our inserted branch
        final String method;
        final long cseq;
        final SIPRequest forwarded;     // the request we put on the wire (with our Via + target)
        final InetSocketAddress target;
        final String targetTransport;
        final long createdMillis;

        ProxyTransaction(String callId, String upstreamBranch, String downstreamBranch,
                         String method, long cseq, SIPRequest forwarded,
                         InetSocketAddress target, String targetTransport) {
            this.callId = callId;
            this.upstreamBranch = upstreamBranch;
            this.downstreamBranch = downstreamBranch;
            this.method = method;
            this.cseq = cseq;
            this.forwarded = forwarded;
            this.target = target;
            this.targetTransport = targetTransport;
            this.createdMillis = System.currentTimeMillis();
        }
    }

    /**
     * Validate and forward a request (§16.3, §16.6). {@code null} / non-SIP raw
     * request and every validation failure return a rejected {@link Result};
     * nothing is put on the wire and no dialog state is touched.
     */
    public Result forward(SendProxyRequest cmd) {
        if (cmd == null || cmd.rawRequest() == null || cmd.rawRequest().isBlank()) {
            return Result.rejected(400, "Bad Request");
        }
        SIPRequest request;
        try {
            SIPMessage parsed = new StringMsgParser().parseSIPMessage(
                    cmd.rawRequest().getBytes(StandardCharsets.UTF_8), true, false, null);
            if (!(parsed instanceof SIPRequest req)) {
                return Result.rejected(400, "Bad Request");
            }
            request = req;
        } catch (Exception e) {
            LOG.warn("[sip-proxy] unparseable request callId={}: {}", cmd.callId(), e.toString());
            return Result.rejected(400, "Bad Request");
        }

        // §16.3 item 3: Max-Forwards == 0 → 483 (Too Many Hops), do not forward.
        MaxForwardsHeader maxForwards = (MaxForwardsHeader) request.getHeader(MaxForwardsHeader.NAME);
        if (maxForwards != null && maxForwards.getMaxForwards() <= 0) {
            return Result.rejected(483, "Too Many Hops");
        }

        // §16.3 item 4: a Via whose branch we placed before means the request looped back → 482.
        if (containsOwnBranch(request)) {
            return Result.rejected(482, "Loop Detected");
        }

        // §16.5: the proxy core computed one target. No target / not a SIP URI → 480.
        SipURI target;
        try {
            URI uri = addressFactory.createURI(cmd.targetUri());
            if (!(uri instanceof SipURI sip)) {
                return Result.rejected(480, "Temporarily Unavailable");
            }
            target = sip;
        } catch (Exception e) {
            return Result.rejected(480, "Temporarily Unavailable");
        }
        String proto = target.getTransportParam() != null
                ? target.getTransportParam().toUpperCase(Locale.ROOT) : "UDP";
        InetSocketAddress targetPeer;
        try {
            targetPeer = new InetSocketAddress(InetAddress.getByName(target.getHost()),
                    target.getPort() > 0 ? target.getPort() : 5060);
        } catch (Exception e) {
            LOG.warn("[sip-proxy] unresolvable target {} callId={}", cmd.targetUri(), cmd.callId());
            return Result.rejected(480, "Temporarily Unavailable");
        }

        String upstreamBranch = topBranch(request);

        // §16.6 item 2: Request-URI becomes the target for this next hop. When the
        // proxy core's target set is the received Request-URI itself (a loose-routing
        // hop with a Route value remaining, §16.12.1.1 rfc3261.txt:6671-6677), it
        // passes that URI as requestUri and targetUri selects only the next hop
        // (§16.6 item 7); the Request-URI is then unchanged.
        SipURI requestUri = target;
        if (cmd.requestUri() != null && !cmd.requestUri().isBlank()) {
            try {
                URI uri = addressFactory.createURI(cmd.requestUri());
                if (!(uri instanceof SipURI sip)) {
                    return Result.rejected(400, "Bad Request");
                }
                requestUri = sip;
            } catch (Exception e) {
                return Result.rejected(400, "Bad Request");
            }
        }
        request.setRequestURI(requestUri);
        // §16.6 item 3: decrement Max-Forwards, or add 70 when absent.
        int nextMaxForwards = maxForwards != null ? maxForwards.getMaxForwards() - 1 : 70;
        try {
            request.setHeader(headerFactory.createMaxForwardsHeader(nextMaxForwards));
        } catch (Exception e) {
            return Result.rejected(500, "Server Internal Error");
        }
        // §16.6 item 4: stay on the dialog path only when the caller asked for it.
        if (cmd.recordRoute()) {
            try {
                SipURI rrUri = addressFactory.createSipURI(config.contactUser(), localHost());
                rrUri.setPort(localPort(proto));
                rrUri.setLrParam();
                RecordRouteHeader rr = headerFactory.createRecordRouteHeader(
                        addressFactory.createAddress(rrUri));
                request.addFirst(rr);
            } catch (Exception e) {
                // Caller asked to stay on the path (§16.6 item 4); forwarding without
                // the Record-Route would silently break the dialog path. Fail visibly.
                LOG.warn("[sip-proxy] cannot insert Record-Route callId={}: {}", cmd.callId(), e.toString());
                return Result.rejected(500, "Server Internal Error");
            }
        }
        // §16.6 item 8: insert our Via before the existing Via values, fresh branch.
        String branch;
        try {
            ViaHeader via = headerFactory.createViaHeader(
                    localHost(), localPort(proto), proto, "z9hG4bK-" + newTag());
            request.addFirst(via);
            branch = via.getBranch();
        } catch (Exception e) {
            LOG.warn("[sip-proxy] cannot insert Via callId={}: {}", cmd.callId(), e.toString());
            return Result.rejected(500, "Server Internal Error");
        }
        emittedBranches.put(branch, System.currentTimeMillis());

        // §16.6 item 10: send downstream. Transport failure behaves as 503 (§16.9).
        byte[] wire;
        try {
            wire = request.encodeAsBytes(proto);
        } catch (Exception e) {
            LOG.warn("[sip-proxy] encode failed callId={}: {}", cmd.callId(), e.toString());
            return Result.rejected(500, "Server Internal Error");
        }
        // Register the transaction BEFORE putting bytes on the wire: a response
        // can arrive re-entrantly during send(), and onResponse keys on byDownstream.
        long cseq = request.getCSeq() != null ? request.getCSeq().getSeqNumber() : 0L;
        ProxyTransaction tx = new ProxyTransaction(cmd.callId(), upstreamBranch, branch,
                request.getMethod(), cseq, request, targetPeer, proto);
        byUpstream.put(upstreamBranch, tx);
        byDownstream.put(branch, tx);

        SipTransport transport = transportFor(proto);
        if (transport == null || !transport.send(wire, targetPeer)) {
            LOG.warn("[sip-proxy] no transport / send failed for target {} callId={}",
                    cmd.targetUri(), cmd.callId());
            removeTransaction(tx);
            emittedBranches.remove(branch);
            return Result.rejected(503, "Service Unavailable");
        }
        LOG.debug("[sip-proxy] forwarded {} callId={} branch={} → {}",
                request.getMethod(), cmd.callId(), branch, cmd.targetUri());
        return Result.ok();
    }

    /**
     * §16.7 item 3: a response whose top Via is ours is stripped of that Via and
     * forwarded to the location in the next Via. Returns {@code true} when the
     * response was consumed by the proxy path (never handed to dialog state).
     */
    public boolean onResponse(SIPResponse resp) {
        String branch = topBranch(resp);
        if (branch == null || !emittedBranches.containsKey(branch)) {
            return false;
        }
        ProxyTransaction tx = byDownstream.get(branch);
        if (tx == null) {
            // Our branch, but the transaction is already closed: a retransmission of an
            // already-forwarded final response. Absorb, never leak into dialog state.
            return true;
        }
        int status = resp.getStatusCode();
        // §16.7 item 5: a stateful proxy MUST NOT forward 100 (Trying).
        if (status == 100) {
            return true;
        }
        resp.removeFirst(ViaHeader.NAME);
        ViaHeader next = (ViaHeader) resp.getHeader(ViaHeader.NAME);
        if (next == null) {
            // No Via left → the response was meant for this element, not for upstream.
            return true;
        }
        boolean finalResponse = status >= 200;
        forwardUpstream(resp, next, branch);
        if (finalResponse) {
            removeTransaction(tx);
        }
        return true;
    }

    /**
     * §16.10: a CANCEL whose top Via branch matches a proxied INVITE is answered
     * 200 upstream and its downstream INVITE is cancelled with the same branch
     * (§9.1). Returns {@code true} when the proxy path consumed the CANCEL.
     */
    public boolean onCancel(SIPRequest cancel, InetSocketAddress peer, String transport) {
        String branch = topBranch(cancel);
        ProxyTransaction tx = branch == null ? null : byUpstream.get(branch);
        if (tx == null || !Request.INVITE.equals(tx.method)) {
            return false;
        }
        // §16.10 / §9.2: answer 200 to the CANCEL (UAS role) on the request's source.
        try {
            SIPResponse ok = cancel.createResponse(200, "OK");
            String proto = transport != null ? transport.toUpperCase(Locale.ROOT) : "UDP";
            SipTransport t = transportFor(proto);
            if (t != null) {
                t.send(ok.encodeAsBytes(proto), peer);
            } else {
                LOG.warn("[sip-proxy] no transport to answer CANCEL callId={}", tx.callId);
            }
        } catch (Exception e) {
            LOG.warn("[sip-proxy] CANCEL 200 failed callId={}: {}", tx.callId, e.toString());
        }
        // §9.1: the downstream CANCEL copies the INVITE's branch, CSeq and Request-URI.
        try {
            SIPRequest downstreamCancel = tx.forwarded.createCancelRequest();
            downstreamCancel.removeHeader("Require");
            downstreamCancel.removeHeader("Proxy-Require");
            SipTransport t = transportFor(tx.targetTransport);
            if (t != null) {
                t.send(downstreamCancel.encodeAsBytes(tx.targetTransport), tx.target);
                LOG.debug("[sip-proxy] CANCEL forwarded callId={} branch={}", tx.callId, tx.downstreamBranch);
            } else {
                LOG.warn("[sip-proxy] no transport to forward CANCEL callId={}", tx.callId);
            }
        } catch (Exception e) {
            LOG.warn("[sip-proxy] CANCEL forward failed callId={}: {}", tx.callId, e.toString());
        }
        return true;
    }

    /** Drop proxy state past Timer J/H; returns the number of transactions swept. */
    public int sweep(long nowMillis) {
        emittedBranches.entrySet().removeIf(e -> nowMillis - e.getValue() > LINGER_MILLIS);
        int before = byDownstream.size();
        byDownstream.values().removeIf(tx -> nowMillis - tx.createdMillis > LINGER_MILLIS);
        for (ProxyTransaction tx : byUpstream.values()) {
            if (nowMillis - tx.createdMillis > LINGER_MILLIS) {
                byUpstream.remove(tx.upstreamBranch, tx);
            }
        }
        return before - byDownstream.size();
    }

    public void clear() {
        emittedBranches.clear();
        byUpstream.clear();
        byDownstream.clear();
    }

    public int transactionCount() {
        return byDownstream.size();
    }

    // ── helpers ─────────────────────────────────────────────────────

    private boolean containsOwnBranch(SIPRequest request) {
        java.util.ListIterator<?> it = request.getHeaders(ViaHeader.NAME);
        while (it != null && it.hasNext()) {
            Object h = it.next();
            if (h instanceof ViaHeader via && via.getBranch() != null
                    && emittedBranches.containsKey(via.getBranch())) {
                return true;
            }
        }
        return false;
    }

    private void forwardUpstream(SIPResponse resp, ViaHeader next, String branch) {
        try {
            String proto = next.getTransport() != null
                    ? next.getTransport().toUpperCase(Locale.ROOT) : "UDP";
            InetSocketAddress upstream = new InetSocketAddress(
                    InetAddress.getByName(next.getHost()), next.getPort() > 0 ? next.getPort() : 5060);
            SipTransport t = transportFor(proto);
            if (t != null) {
                t.send(resp.encodeAsBytes(proto), upstream);
                LOG.debug("[sip-proxy] response forwarded upstream branch={} status={}",
                        branch, resp.getStatusCode());
            } else {
                LOG.warn("[sip-proxy] no transport to forward response upstream branch={}", branch);
            }
        } catch (Exception e) {
            LOG.warn("[sip-proxy] response forward failed branch={}: {}", branch, e.toString());
        }
    }

    private void removeTransaction(ProxyTransaction tx) {
        byDownstream.remove(tx.downstreamBranch, tx);
        byUpstream.remove(tx.upstreamBranch, tx);
    }

    private SipTransport transportFor(String proto) {
        // No fallback to another protocol's transport: sending TCP bytes over UDP
        // (or vice versa) would be a silent protocol change. Absence fails visibly.
        return transports.get(proto);
    }

    private static String topBranch(SIPMessage msg) {
        ViaHeader via = msg.getTopmostVia();
        return via == null ? "" : via.getBranch() == null ? "" : via.getBranch();
    }

    private String localHost() {
        String host = config.host();
        if (host == null || host.isEmpty() || "0.0.0.0".equals(host) || "::".equals(host)) {
            try {
                return InetAddress.getLocalHost().getHostAddress();
            } catch (Exception e) {
                return "127.0.0.1";
            }
        }
        return host;
    }

    private int localPort(String proto) {
        return switch (proto) {
            case "TCP" -> config.tcpPort() > 0 ? config.tcpPort() : 5060;
            case "TLS" -> config.tlsPort() > 0 ? config.tlsPort() : 5061;
            case "SCTP" -> config.sctpPort() > 0 ? config.sctpPort() : 5060;
            default -> config.udpPort() > 0 ? config.udpPort() : 5060;
        };
    }

    private static String newTag() {
        return Long.toHexString(ThreadLocalRandom.current().nextLong() & 0x7fffffffffffffffL);
    }
}
