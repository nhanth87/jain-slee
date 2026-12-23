/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.sipservlet.command.SendProxyRequest;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import com.microjainslee.ra.sipservlet.proxy.SipProxyEngine;
import com.microjainslee.ra.sipservlet.transport.SipTransport;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * RFC 3261 §16 proxy-mode slice at the RA boundary (transport-level).
 *
 * <p>The proxy path is a distinct forwarding engine ({@link SipProxyEngine}) from
 * the B2BUA relay leg: a forwarded request keeps Call-ID / From / To / Contact and
 * only gains our Via (fresh branch) and a decremented Max-Forwards; no
 * {@link DialogRegistry} state is created and no tag is rewritten.</p>
 */
public class SipProxyForwardTest {

    private static final InetSocketAddress UPSTREAM = new InetSocketAddress("10.0.0.9", 45000);
    private static final InetSocketAddress DOWNSTREAM = new InetSocketAddress("127.0.0.1", 5062);
    private static final String TARGET = "sip:bob@127.0.0.1:5062";

    private static final class CapturingTransport implements SipTransport {
        record Sent(String wire, InetSocketAddress target) {}
        final List<Sent> sent = new ArrayList<>();
        /** One-shot hook run inside send(), after capture (re-entrant response injection). */
        Runnable onNextSend;

        @Override public void start() { }
        @Override public void stop() { }
        @Override public String protocol() { return "UDP"; }

        @Override
        public boolean send(byte[] data, InetSocketAddress target) {
            sent.add(new Sent(new String(data, StandardCharsets.UTF_8), target));
            Runnable hook = onNextSend;
            onNextSend = null;
            if (hook != null) {
                hook.run();
            }
            return true;
        }
    }

    private static final class RecordingBootstrapPort implements RaBootstrapPort {
        final List<SleeEvent> firedEvents = new ArrayList<>();

        @Override public ActivityHandle createActivityHandle(String id) { return () -> id; }
        @Override public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) { firedEvents.add(event); }
        @Override public void endActivity(ActivityHandle handle) { }
    }

    private SipServletResourceAdaptor ra;
    private RecordingBootstrapPort bootstrap;
    private CapturingTransport transport;

    @Before
    public void setUp() {
        ra = new SipServletResourceAdaptor();
        bootstrap = new RecordingBootstrapPort();
        SipRaConfig config = new SipRaConfig();
        config.setHost("127.0.0.1");
        config.setUdpPort(5060);
        config.setTcpPort(0);
        config.setSctpPort(0);
        config.setTlsPort(0);
        config.setDnsEnabled(false);
        ra.setConfig(config);
        ra.setBootstrapPort(bootstrap);
        transport = new CapturingTransport();
        Map<String, SipTransport> transports = new HashMap<>();
        transports.put("UDP", transport);
        ra.setProxyEngine(new SipProxyEngine(config, transports));
        ra.raConfigure();
        ra.raActive();
    }

    @After
    public void tearDown() {
        ra.raUnconfigure();
    }

    // ── (a) §16.3 item 3: Max-Forwards == 0 → 483, nothing forwarded ──────

    @Test
    public void maxForwardsZeroRejectsWith483AndForwardsNothing() {
        String callId = "proxy-mf0";
        String raw = invite(callId, "z9hG4bK-mf0", "alice-tag", "sip:alice@10.0.0.9:5060",
                "sip:bob@example.com", "0", "");
        int before = bootstrap.firedEvents.size();

        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET));

        assertEquals("Max-Forwards 0 must not be forwarded", 0, transport.sent.size());
        SipResponseEvent failure = lastFailure();
        assertNotNull("a visible failure must be surfaced", failure);
        assertEquals(483, failure.statusCode());
        assertEquals("INVITE", failure.cseqMethod());
        assertNull("no dialog created for a rejected proxy forward", ra.dialogRegistry().find(callId));
    }

    // ── (b) §16.6: our Via + branch, decremented Max-Forwards, everything else preserved, no dialog ──

    @Test
    public void forwardedInviteCarriesOurViaBranchAndDecrementedMaxForwardsPreservingEverything() {
        String callId = "proxy-fwd";
        String sdp = "v=0\r\no=- 1 1 IN IP4 10.0.0.1\r\n";
        String raw = "INVITE sip:bob@example.com SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bK-upstream\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:bob@example.com>\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Contact: <sip:alice@10.0.0.9:5060>\r\n"
                + "Subject: proxy test\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + sdp.length() + "\r\n\r\n" + sdp;

        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET));

        assertEquals(1, transport.sent.size());
        String wire = transport.sent.get(0).wire();
        // §16.6 item 2: Request-URI = target; item 8: our Via with magic-cookie branch; item 3: Max-Forwards - 1.
        assertTrue("Request-URI is the target: " + wire, wire.startsWith("INVITE sip:bob@127.0.0.1:5062 SIP/2.0"));
        assertTrue("our Via with a fresh branch", wire.contains("Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-"));
        assertTrue("Max-Forwards decremented", wire.contains("Max-Forwards: 69"));
        // End-to-end fields byte-preserved: Call-ID, tags, Contact, header, body.
        assertTrue("Call-ID preserved", wire.contains("Call-ID: " + callId));
        assertTrue("From tag preserved", wire.contains("From: <sip:alice@example.com>;tag=alice-tag"));
        assertTrue("To preserved (no tag)", wire.contains("To: <sip:bob@example.com>"));
        assertTrue("Contact preserved", wire.contains("Contact: <sip:alice@10.0.0.9:5060>"));
        assertTrue("end-to-end header preserved", wire.contains("Subject: proxy test"));
        assertTrue("body preserved", wire.contains(sdp));
        // No Record-Route unless asked (§16.6 item 4 is the proxy's choice).
        assertFalse("no Record-Route by default", wire.contains("Record-Route:"));
        assertEquals("forwarded to the target peer", 5062, transport.sent.get(0).target().getPort());
        assertNull("no dialog created for a forwarded request", ra.dialogRegistry().find(callId));
    }

    @Test
    public void recordRouteInsertsLrValueWhenRequested() {
        String raw = invite("proxy-rr", "z9hG4bK-rr", "alice-tag", "sip:alice@10.0.0.9:5060",
                "sip:bob@example.com", "70", "");
        ra.sendOutboundLocal(new SendProxyRequest("proxy-rr", raw, TARGET, true));
        String wire = transport.sent.get(0).wire();
        // §16.6 item 4: SIP URI with lr parameter, before existing Record-Route values.
        assertTrue("Record-Route must carry an lr URI", wire.contains("Record-Route: <sip:mjsl@127.0.0.1:5060;lr>"));
    }

    // ── (c) §16.7 item 3: response strips our Via and forwards upstream unchanged ──

    @Test
    public void responseStripsOurViaAndForwardsUpstreamUnchanged() {
        String callId = "proxy-resp";
        String upstreamVia = "SIP/2.0/UDP 10.0.0.9:45000;branch=z9hG4bK-upstream";
        String raw = "INVITE sip:bob@example.com SIP/2.0\r\n"
                + "Via: " + upstreamVia + "\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:bob@example.com>\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Contact: <sip:alice@10.0.0.9:45000>\r\n"
                + "Content-Length: 0\r\n\r\n";
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET));
        String forwarded = transport.sent.get(0).wire();
        String ourBranch = branch(forwarded);
        transport.sent.clear();

        String response = "SIP/2.0 200 OK\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=" + ourBranch + "\r\n"
                + "Via: " + upstreamVia + "\r\n"
                + "To: <sip:bob@example.com>;tag=bob-tag\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Contact: <sip:bob@127.0.0.1:5062>\r\n"
                + "Content-Length: 0\r\n\r\n";
        ra.onRawMessage(response.getBytes(StandardCharsets.US_ASCII), DOWNSTREAM, "UDP");

        assertEquals("one response forwarded upstream", 1, transport.sent.size());
        String upstream = transport.sent.get(0).wire();
        assertFalse("our Via is stripped", upstream.contains(ourBranch));
        assertTrue("the next (upstream) Via is preserved", upstream.contains("Via: " + upstreamVia));
        assertTrue("status line unchanged", upstream.startsWith("SIP/2.0 200 OK"));
        assertTrue("To tag unchanged", upstream.contains("To: <sip:bob@example.com>;tag=bob-tag"));
        assertTrue("Contact unchanged", upstream.contains("Contact: <sip:bob@127.0.0.1:5062>"));
        assertEquals("sent to the next Via sent-by", 45000, transport.sent.get(0).target().getPort());
        assertNull("no dialog created for a proxied response", ra.dialogRegistry().find(callId));
    }

    @Test
    public void responseWhoseTopViaIsNotOursIsNotForwardedAsProxyResponse() {
        String callId = "proxy-foreign";
        String raw = invite(callId, "z9hG4bK-upstream", "alice-tag", "sip:alice@10.0.0.9:5060",
                "sip:bob@example.com", "70", "");
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET));
        transport.sent.clear();

        // A response whose top Via is a foreign branch is not ours: not consumed by the proxy path.
        String foreign = "SIP/2.0 200 OK\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:9999;branch=z9hG4bK-someone-else\r\n"
                + "To: <sip:bob@example.com>;tag=bob-tag\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: 0\r\n\r\n";
        ra.onRawMessage(foreign.getBytes(StandardCharsets.US_ASCII), DOWNSTREAM, "UDP");

        assertEquals("foreign response must not be forwarded upstream", 0, transport.sent.size());
    }

    // ── (d) §16.3 item 4: our own Via/branch present → 482 ──

    @Test
    public void loopDetectedReturns482AndForwardsNothing() {
        String callId = "proxy-loop";
        String raw1 = invite(callId, "z9hG4bK-first", "alice-tag", "sip:alice@10.0.0.9:5060",
                "sip:bob@example.com", "70", "");
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw1, TARGET));
        assertEquals(1, transport.sent.size());
        String ourBranch = branch(transport.sent.get(0).wire());

        // The request loops back carrying our own Via/branch.
        String raw2 = "INVITE sip:bob@example.com SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=" + ourBranch + "\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bK-upstream\r\n"
                + "Max-Forwards: 69\r\n"
                + "To: <sip:bob@example.com>\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: 0\r\n\r\n";
        int before = bootstrap.firedEvents.size();
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw2, TARGET));

        assertEquals("loop must not be forwarded again", 1, transport.sent.size());
        SipResponseEvent failure = lastFailure();
        assertNotNull(failure);
        assertEquals(482, failure.statusCode());
    }

    // ── (e) §16.10: CANCEL forwarded with the matching branch ──

    @Test
    public void cancelForwardedWithMatchingBranch() {
        String callId = "proxy-cancel";
        String upstreamBranch = "z9hG4bK-upstream";
        String raw = invite(callId, upstreamBranch, "alice-tag", "sip:alice@10.0.0.9:45000",
                "sip:bob@example.com", "70", "");
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET));
        String ourBranch = branch(transport.sent.get(0).wire());
        transport.sent.clear();

        String cancel = "CANCEL sip:bob@example.com SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:45000;branch=" + upstreamBranch + "\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:bob@example.com>\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 CANCEL\r\n"
                + "Content-Length: 0\r\n\r\n";
        ra.onRawMessage(cancel.getBytes(StandardCharsets.US_ASCII), UPSTREAM, "UDP");

        assertEquals("200 to CANCEL + downstream CANCEL", 2, transport.sent.size());
        boolean saw200 = false;
        boolean sawCancel = false;
        for (CapturingTransport.Sent m : transport.sent) {
            if (m.wire().startsWith("SIP/2.0 200")) {
                saw200 = true;
                assertEquals("200 to CANCEL goes upstream", 45000, m.target().getPort());
            } else if (m.wire().startsWith("CANCEL ")) {
                sawCancel = true;
                assertEquals("§9.1: downstream CANCEL reuses the INVITE branch", ourBranch, branch(m.wire()));
                assertEquals("downstream CANCEL goes to the target", 5062, m.target().getPort());
            }
        }
        assertTrue("CANCEL is answered 200 upstream", saw200);
        assertTrue("CANCEL is forwarded downstream", sawCancel);
        assertNull("no dialog created for a proxied CANCEL", ra.dialogRegistry().find(callId));
    }

    // ── (f) in-dialog BYE forwarded through the proxy with Route preserved ──

    @Test
    public void inDialogByeForwardedWithRoutePreserved() {
        String callId = "proxy-bye";
        String raw = "BYE sip:bob@example.com SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:45000;branch=z9hG4bK-bye-upstream\r\n"
                + "Max-Forwards: 70\r\n"
                + "Route: <sip:p1.example.com;lr>\r\n"
                + "Route: <sip:p2.example.com;lr>\r\n"
                + "To: <sip:bob@example.com>;tag=bob-tag\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 2 BYE\r\n"
                + "Content-Length: 0\r\n\r\n";

        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET));

        assertEquals(1, transport.sent.size());
        String wire = transport.sent.get(0).wire();
        assertTrue("Request-URI is the target", wire.startsWith("BYE sip:bob@127.0.0.1:5062 SIP/2.0"));
        assertTrue("Route values preserved (loose routing)", wire.contains("Route:")
                && wire.contains("p1.example.com") && wire.contains("p2.example.com"));
        assertTrue("To tag preserved", wire.contains("To: <sip:bob@example.com>;tag=bob-tag"));
        assertTrue("From tag preserved", wire.contains("From: <sip:alice@example.com>;tag=alice-tag"));
        assertTrue("Max-Forwards decremented", wire.contains("Max-Forwards: 69"));
        assertTrue("our Via with fresh branch", wire.contains("branch=z9hG4bK-"));
        assertNull("no dialog created for a forwarded BYE", ra.dialogRegistry().find(callId));
    }

    // ── (f2) loose-routing hop with a remaining Route: RURI kept, next hop = target ──
    // RFC 3261 §16.12.1.1 (rfc3261.txt:6671-6677): P1 removes its own Route value, does
    // not change the Request-URI and forwards to the next Route (§16.6 item 7).

    @Test
    public void inDialogByeWithExplicitRequestUriKeepsRequestUriAndSendsToTarget() {
        String callId = "proxy-bye-keep-ruri";
        String raw = "BYE sip:bob@example.com SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:45000;branch=z9hG4bK-bye-upstream2\r\n"
                + "Max-Forwards: 70\r\n"
                + "Route: <sip:p2.example.com;lr>\r\n"
                + "To: <sip:bob@example.com>;tag=bob-tag\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 2 BYE\r\n"
                + "Content-Length: 0\r\n\r\n";

        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET, false, "sip:bob@example.com"));

        assertEquals(1, transport.sent.size());
        assertEquals("next hop is the target", 5062, transport.sent.get(0).target().getPort());
        String wire = transport.sent.get(0).wire();
        assertTrue("Request-URI is kept, not replaced by the next hop",
                wire.startsWith("BYE sip:bob@example.com SIP/2.0"));
        assertTrue("remaining Route preserved", wire.contains("p2.example.com"));
        assertTrue("Max-Forwards decremented", wire.contains("Max-Forwards: 69"));
        assertNull("no dialog created for a forwarded BYE", ra.dialogRegistry().find(callId));
    }

    // ── §16.5: no target → 480 (visible failure, nothing forwarded) ──

    @Test
    public void noTargetRejectsWith480AndForwardsNothing() {
        String callId = "proxy-notarget";
        String raw = invite(callId, "z9hG4bK-nt", "alice-tag", "sip:alice@10.0.0.9:5060",
                "sip:bob@example.com", "70", "");
        int before = bootstrap.firedEvents.size();
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, ""));
        assertEquals("no target must not be forwarded", 0, transport.sent.size());
        SipResponseEvent failure = lastFailure();
        assertNotNull(failure);
        assertEquals(480, failure.statusCode());
    }

    // ── §16.7 item 5: 100 Trying is consumed, not forwarded ──

    @Test
    public void provisional100TryingIsNotForwardedUpstream() {
        String callId = "proxy-100";
        String raw = invite(callId, "z9hG4bK-100", "alice-tag", "sip:alice@10.0.0.9:45000",
                "sip:bob@example.com", "70", "");
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET));
        String ourBranch = branch(transport.sent.get(0).wire());
        transport.sent.clear();

        String trying = "SIP/2.0 100 Trying\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=" + ourBranch + "\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:45000;branch=z9hG4bK-100\r\n"
                + "To: <sip:bob@example.com>\r\n"
                + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: 0\r\n\r\n";
        ra.onRawMessage(trying.getBytes(StandardCharsets.US_ASCII), DOWNSTREAM, "UDP");

        assertEquals("100 Trying is not forwarded upstream", 0, transport.sent.size());
        assertNull("no dialog created for a proxied 100", ra.dialogRegistry().find(callId));
    }

    // ── §16.9: target transport not available → 503, nothing sent on another protocol ──

    @Test
    public void tcpTargetWithNoTcpTransportRejects503AndSendsNothing() {
        String callId = "proxy-tcp-none";
        String raw = invite(callId, "z9hG4bK-tcp", "alice-tag", "sip:alice@10.0.0.9:5060",
                "sip:bob@example.com", "70", "");
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, "sip:bob@127.0.0.1:5062;transport=tcp"));
        assertEquals("no silent fallback onto the UDP transport", 0, transport.sent.size());
        SipResponseEvent failure = lastFailure();
        assertNotNull(failure);
        assertEquals(503, failure.statusCode());
    }

    // ── §16.7 during send: a response arriving re-entrantly inside send() is forwarded ──

    @Test
    public void responseArrivingDuringSendIsForwardedNotAbsorbed() {
        String callId = "proxy-race";
        String upstreamVia = "SIP/2.0/UDP 10.0.0.9:45000;branch=z9hG4bK-upstream";
        String raw = invite(callId, "z9hG4bK-upstream", "alice-tag", "sip:alice@10.0.0.9:45000",
                "sip:bob@example.com", "70", "");
        transport.onNextSend = () -> {
            String ourBranch = branch(transport.sent.get(0).wire());
            String response = "SIP/2.0 200 OK\r\n"
                    + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=" + ourBranch + "\r\n"
                    + "Via: " + upstreamVia + "\r\n"
                    + "To: <sip:bob@example.com>;tag=bob-tag\r\n"
                    + "From: <sip:alice@example.com>;tag=alice-tag\r\n"
                    + "Call-ID: " + callId + "\r\n"
                    + "CSeq: 1 INVITE\r\n"
                    + "Content-Length: 0\r\n\r\n";
            ra.onRawMessage(response.getBytes(StandardCharsets.US_ASCII), DOWNSTREAM, "UDP");
        };
        ra.sendOutboundLocal(new SendProxyRequest(callId, raw, TARGET));
        // sent[0] = forwarded INVITE downstream; sent[1] = 200 forwarded upstream during send.
        assertEquals(2, transport.sent.size());
        assertTrue(transport.sent.get(1).wire().startsWith("SIP/2.0 200 OK"));
        assertEquals(45000, transport.sent.get(1).target().getPort());
    }

    // ── helpers ──────────────────────────────────────────────────────

    private SipResponseEvent lastFailure() {
        for (int i = bootstrap.firedEvents.size() - 1; i >= 0; i--) {
            if (bootstrap.firedEvents.get(i) instanceof SipResponseEvent r && r.statusCode() >= 400) {
                return r;
            }
        }
        return null;
    }

    private static String branch(String msg) {
        // NIST encodes several Via values as one comma-separated line; the topmost Via is the
        // first value, so stop at the first ";branch=" (non-greedy) and first ",".
        Matcher m = Pattern.compile("(?m)^Via: .*?;branch=([^;,\\s]+)").matcher(msg);
        assertTrue("no Via branch in:\n" + msg, m.find());
        return m.group(1);
    }

    private static String invite(String callId, String branch, String fromTag, String contactUri,
                                 String target, String maxForwards, String body) {
        String bodyHeaders = body.isEmpty() ? "" : "Content-Type: application/sdp\r\n";
        return "INVITE " + target + " SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=" + branch + "\r\n"
                + "Max-Forwards: " + maxForwards + "\r\n"
                + "To: <sip:bob@example.com>\r\n"
                + "From: <sip:alice@example.com>;tag=" + fromTag + "\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Contact: <" + contactUri + ">\r\n"
                + bodyHeaders
                + "Content-Length: " + body.length() + "\r\n\r\n" + body;
    }
}
