/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.ra.sipservlet.SipRaConfig;
import com.microjainslee.ra.sipservlet.command.SendAck;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendCancel;
import com.microjainslee.ra.sipservlet.command.SendInfo;
import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendMessage;
import com.microjainslee.ra.sipservlet.command.SendNotify;
import com.microjainslee.ra.sipservlet.command.SendPrack;
import com.microjainslee.ra.sipservlet.command.SendRegister;
import com.microjainslee.ra.sipservlet.command.SendReinvite;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SendSdpUpdate;
import com.microjainslee.ra.sipservlet.command.SendSubscribe;
import com.microjainslee.ra.sipservlet.command.SendUpdate;
import com.microjainslee.ra.sipservlet.command.SipLeg;
import com.microjainslee.ra.sipservlet.command.SipOutboundCommand;
import com.microjainslee.ra.sipservlet.ims.ImsSipHeaderNames;
import com.microjainslee.ra.sipservlet.transport.SipTransport;

import gov.nist.javax.sip.address.AddressFactoryImpl;
import gov.nist.javax.sip.header.HeaderFactoryImpl;
import gov.nist.javax.sip.message.MessageFactoryImpl;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.message.SIPRequest;
import gov.nist.javax.sip.message.SIPResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.sip.address.Address;
import javax.sip.address.SipURI;
import javax.sip.address.URI;
import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.ContentTypeHeader;
import javax.sip.header.ExpiresHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.MaxForwardsHeader;
import javax.sip.header.RSeqHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Default {@link SipOutboundSender} — encodes SIP messages with the NIST
 * (JAIN-SIP RI) message classes and writes them through the RA's Netty
 * transports.
 *
 * <p>Responses are derived from the dialog's last inbound request and sent
 * back to the peer address / transport the request arrived on
 * (RFC 3261 §18.2.2). In-dialog requests (BYE, ACK, re-INVITE SDP update)
 * are built by reversing the stored request's From/To and targeting its
 * Contact. Out-of-dialog INVITEs are built from scratch and resolved via
 * the request-URI host/port.
 *
 * <p>ICE/keep-alive commands are handled by the RA itself and never reach
 * this sender.
 */
public final class NettySipOutboundSender implements SipOutboundSender {

    private static final Logger LOG = LogManager.getLogger(NettySipOutboundSender.class);

    private final SipRaConfig config;
    private final DialogRegistry dialogs;
    /** protocol name (upper case) → transport. */
    private final Map<String, SipTransport> transports;
    /** callId → locally generated To-tag (stable per dialog). */
    private final Map<String, String> localTags = new ConcurrentHashMap<>();

    private final MessageFactoryImpl messageFactory = new MessageFactoryImpl();
    private final HeaderFactoryImpl headerFactory = new HeaderFactoryImpl();
    private final AddressFactoryImpl addressFactory = new AddressFactoryImpl();
    /** UDP retransmission / Timer B-F for requests this sender puts on the wire. */
    private volatile ClientTransactions clientTransactions;

    public NettySipOutboundSender(SipRaConfig config, DialogRegistry dialogs,
                                  Map<String, SipTransport> transports) {
        this.config = config;
        this.dialogs = dialogs;
        this.transports = transports;
    }

    public void setClientTransactions(ClientTransactions clientTransactions) {
        this.clientTransactions = clientTransactions;
    }

    /**
     * RFC 3261 §17.2.1: {@code 100 Trying} for a new INVITE server transaction, sent by the
     * transaction layer so the UAC stops retransmitting while the TU works.
     */
    public DialogRegistry.SentMessage sendTrying(SIPRequest invite, InetSocketAddress peer, String transport)
            throws Exception {
        SIPResponse trying = invite.createResponse(100, "Trying");
        DialogRegistry.SentMessage sent = transmit(trying, transport, peer);
        if (sent != null) {
            dialogs.recordServerResponse(invite, sent);
        }
        return sent;
    }

    /** Called by DialogRegistry owners when a dialog is torn down. */
    public void forgetDialog(String callId) {
        localTags.remove(callId);
    }

    @Override
    public boolean send(SipOutboundCommand cmd) {
        try {
            return switch (cmd) {
                case SendResponse c  -> {
                    sendResponse(c.callId(), c.statusCode(), c.reason(), c.sdp(), c.headers(), c.cseqMethod());
                    yield true;
                }
                case SendSdpUpdate c -> {
                    sendResponse(c.callId(), 200, "OK", c.sdp(), null, null);
                    yield true;
                }
                case SendBye c       -> { sendBye(c); yield true; }
                case SendAck c       -> { sendAck(c.callId()); yield true; }
                case SendCancel c    -> { sendCancel(c.callId()); yield true; }
                case SendPrack c     -> { sendPrack(c); yield true; }
                case SendUpdate c    -> sendDialogRequest(c.callId(), Request.UPDATE, "application/sdp", c.sdp(),
                        c.headers(), c.leg());
                case SendInfo c      -> sendDialogRequest(c.callId(), Request.INFO, c.contentType(), c.body(),
                        null, c.leg());
                case SendReinvite c  -> sendDialogRequest(c.callId(), Request.INVITE, "application/sdp", c.sdp(),
                        c.headers(), c.leg());
                case SendInvite c    -> { sendInvite(c); yield true; }
                case SendRegister c  -> sendRegister(c);
                case SendMessage c   -> { sendMessage(c); yield true; }
                case SendNotify c    -> sendNotify(c);
                case SendSubscribe c -> sendSubscribe(c);
                default -> {
                    LOG.warn("[sip-out] unsupported command {} — ignored", cmd.getClass().getSimpleName());
                    yield false;
                }
            };
        } catch (Exception e) {
            LOG.error("[sip-out] failed to send {} for callId={}",
                    cmd.getClass().getSimpleName(), cmd.callId(), e);
            return false;
        }
    }

    // ── responses ──────────────────────────────────────────────────

    /**
     * Answer the pending request of {@code cseqMethod} (or the one {@link DialogRegistry.Dialog#requestToAnswer}
     * picks) toward the address that request came from — the UA or the far end.
     */
    private void sendResponse(String callId, int status, String reason, String sdp,
                              Map<String, String> headers, String cseqMethod) throws Exception {
        DialogRegistry.Dialog dialog = dialogs.find(callId);
        DialogRegistry.Inbound in = dialog == null ? null : dialog.requestToAnswer(cseqMethod);
        if (in == null) {
            LOG.warn("[sip-out] callId={} has no {} request to answer with {}", callId,
                    cseqMethod == null || cseqMethod.isBlank() ? "inbound" : cseqMethod, status);
            return;
        }
        SIPRequest request = in.request();
        SIPResponse response = request.createResponse(status,
                reason != null ? reason : SIPResponse.getReasonPhrase(status));
        ToHeader to = (ToHeader) response.getHeader(ToHeader.NAME);
        if (to != null && to.getTag() == null && status > 100) {
            to.setTag(localTag(callId));
        }
        // §12.1.1: every response that creates or refreshes the dialog carries our Contact, 1xx included.
        if (status > 100 && status < 300 && needsContact(request.getMethod())) {
            response.setHeader(localContact(in.transport()));
        }
        if (headers != null) {
            for (var e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    setHeader(response, e.getKey(), e.getValue());
                }
            }
        }
        if (sdp != null && !sdp.isEmpty()) {
            response.setContent(sdp.getBytes(StandardCharsets.UTF_8), contentTypeHeader("application/sdp"));
        }
        DialogRegistry.SentMessage sent = transmit(response, in.transport(), in.peer());
        if (sent != null) {
            dialogs.recordServerResponse(request, sent);
            dialog.noteAnswered(in, status);
        }
    }

    /**
     * Transaction-layer response to a request the RA answers itself (e.g. 200
     * to an inbound CANCEL, 481 to an unmatched one — RFC 3261 §9.2). The To
     * tag is stable per dialog so it matches the INVITE's eventual answer.
     */
    public DialogRegistry.SentMessage sendTransactionResponse(SIPRequest request, int status,
                                                              String reason, String transport,
                                                              InetSocketAddress peer)
            throws Exception {
        return sendTransactionResponse(request, status, reason, transport, peer, Map.of());
    }

    /**
     * Same, with extra header fields (e.g. {@code Unsupported} on a 420, RFC 3261 §8.2.2.3).
     */
    public DialogRegistry.SentMessage sendTransactionResponse(SIPRequest request, int status,
                                                              String reason, String transport,
                                                              InetSocketAddress peer,
                                                              Map<String, String> headers)
            throws Exception {
        SIPResponse response = request.createResponse(status,
                reason != null ? reason : SIPResponse.getReasonPhrase(status));
        if (status > 100) {
            ToHeader to = (ToHeader) response.getHeader(ToHeader.NAME);
            if (to != null && to.getTag() == null) {
                String callId = request.getCallId() != null ? request.getCallId().getCallId() : "";
                to.setTag(localTag(callId));
            }
        }
        if (headers != null) {
            for (var e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    setHeader(response, e.getKey(), e.getValue());
                }
            }
        }
        DialogRegistry.SentMessage sent = transmit(response, transport, peer);
        if (sent != null) {
            dialogs.recordServerResponse(request, sent);
        }
        return sent;
    }

    // ── in-dialog requests ─────────────────────────────────────────

    /**
     * End the other leg. A BYE received from one side is relayed to the opposite side; without one the far
     * leg is hung up, or the UA when there is no far leg.
     */
    private void sendBye(SendBye cmd) throws Exception {
        DialogRegistry.Dialog dialog = dialogs.find(cmd.callId());
        if (dialog == null) {
            LOG.warn("[sip-out] no dialog state for callId={} — cannot send BYE", cmd.callId());
            return;
        }
        boolean far = dialog.remotePeer() != null && farBase(dialog) != null;
        DialogRegistry.Inbound bye = dialog.inbound(Request.BYE);
        SipLeg leg = bye != null ? opposite(bye.leg()) : far ? SipLeg.FAR : SipLeg.NEAR;
        if (leg == SipLeg.FAR && !far) {
            // RFC 3261 §15.1.2: the UA already ended its dialog and there is nobody behind it. Reversing its BYE
            // would send it back to the UA that hung up, retransmitted on Timer E — the "BYE ping-pong".
            LOG.debug("[sip-out] callId={} — peer already sent BYE, not echoing one back", cmd.callId());
            return;
        }
        SIPRequest request = buildDialogRequest(dialog, leg, Request.BYE, null, null);
        if (request == null) {
            return;
        }
        InetSocketAddress target = legPeer(dialog, leg);
        String transport = legTransport(dialog, leg);
        if (cmd.nextHopUri() != null && !cmd.nextHopUri().isBlank()
                && addressFactory.createURI(cmd.nextHopUri().trim()) instanceof SipURI hop) {
            target = new InetSocketAddress(InetAddress.getByName(hop.getHost()), hop.getPort() > 0 ? hop.getPort() : 5060);
            if (hop.getTransportParam() != null) {
                transport = hop.getTransportParam().toUpperCase(Locale.ROOT);
            }
        }
        transmit(request, transport, target);
    }

    private static SipLeg opposite(SipLeg leg) {
        return leg == SipLeg.FAR ? SipLeg.NEAR : SipLeg.FAR;
    }

    private static InetSocketAddress legPeer(DialogRegistry.Dialog dialog, SipLeg leg) {
        return leg == SipLeg.FAR ? dialog.remotePeer() : dialog.peer();
    }

    private static String legTransport(DialogRegistry.Dialog dialog, SipLeg leg) {
        return leg == SipLeg.FAR ? dialog.remoteTransport() : dialog.transport();
    }

    /** The response our far-leg requests take From / To from (§12.2.1.1). */
    private static SIPResponse farBase(DialogRegistry.Dialog dialog) {
        return dialog.farDialogResponse() != null ? dialog.farDialogResponse() : dialog.lastResponse();
    }

    /**
     * A request inside one leg's dialog (RFC 3261 §12.2.1.1): that leg's tags, remote target, route set and CSeq.
     * Far: we are the UAC, From / To as in our INVITE. Near: we are the UAS, From / To of the UA reversed.
     */
    private SIPRequest buildDialogRequest(DialogRegistry.Dialog dialog, SipLeg leg, String method,
                                          String contentType, String body) throws Exception {
        FromHeader from;
        ToHeader to;
        URI target;
        long number;
        List<String> routes;
        if (leg == SipLeg.FAR) {
            SIPResponse resp = farBase(dialog);
            if (resp == null || dialog.remotePeer() == null) {
                // RFC 3261 §12.1.2/§12.2.1.1/§14.1: an in-dialog request needs dialog state established by a
                // response (remote target, route set, remote tag). With no far response there is no confirmed
                // dialog to re-INVITE; silently dropping the command would hide the failure from the SBB.
                LOG.warn("[sip-out] callId={} has no far dialog (no far response/remote peer) — cannot send {} "
                                + "farLocalTag={} farRemoteTag={} nearLocalTag={} nearRemoteTag={}",
                        dialog.callId, method,
                        dialog.farLocalTag(), dialog.farRemoteTag(),
                        dialog.nearLocalTagValue(), dialog.nearRemoteTag());
                return null;
            }
            FromHeader ours = (FromHeader) resp.getHeader(FromHeader.NAME);
            ToHeader theirs = (ToHeader) resp.getHeader(ToHeader.NAME);
            from = headerFactory.createFromHeader(ours.getAddress(), ours.getTag());
            to = headerFactory.createToHeader(theirs.getAddress(), theirs.getTag());
            target = dialog.farTarget() != null ? (URI) dialog.farTarget().clone() : contactOr(resp, theirs.getAddress());
            number = dialog.nextFarCseq();
            routes = dialog.farRouteSet();
        } else {
            SIPRequest orig = dialog.nearRequest();
            if (orig == null) {
                LOG.warn("[sip-out] callId={} has no UA dialog — cannot send {}", dialog.callId, method);
                return null;
            }
            FromHeader theirs = (FromHeader) orig.getHeader(FromHeader.NAME);
            ToHeader ours = (ToHeader) orig.getHeader(ToHeader.NAME);
            from = headerFactory.createFromHeader(ours.getAddress(),
                    ours.getTag() != null ? ours.getTag() : localTag(dialog.callId));
            to = headerFactory.createToHeader(theirs.getAddress(), theirs.getTag());
            target = contactOr(orig, theirs.getAddress());
            number = dialog.nextNearCseq();
            routes = dialog.nearRouteSet();
        }
        if (!routes.isEmpty() && addressFactory.createAddress(routes.getFirst()).getURI() instanceof SipURI first
                && !first.hasLrParam()) {
            // §12.2.1.1, strict router first: it becomes the Request-URI, the remote target the last Route.
            routes = new ArrayList<>(routes.subList(1, routes.size()));
            routes.add("<" + target + ">");
            target = first;
        }
        String transport = legTransport(dialog, leg);
        List<ViaHeader> vias = new ArrayList<>(1);
        vias.add(localVia(transport));
        SIPRequest request = (SIPRequest) messageFactory.createRequest(target, method,
                headerFactory.createCallIdHeader(dialog.callId), headerFactory.createCSeqHeader(number, method),
                from, to, vias, headerFactory.createMaxForwardsHeader(70));
        if (Request.INVITE.equals(method) || Request.UPDATE.equals(method)) {
            // Contact belongs to target refresh requests; BYE (RFC 3261 Table 2) and PRACK (RFC 3262 Table 1) have none.
            request.setHeader(localContact(transport));
        }
        for (String route : routes) {
            request.addHeader(headerFactory.createHeader("Route", route));
        }
        if (body != null && !body.isEmpty()) {
            request.setContent(body.getBytes(StandardCharsets.UTF_8), contentTypeHeader(contentType));
        }
        return request;
    }

    /** The Contact of a message, or {@code fallback} when it has none. */
    private static URI contactOr(SIPMessage msg, Address fallback) {
        return msg.getHeader(ContactHeader.NAME) instanceof ContactHeader c && c.getAddress() != null
                && c.getAddress().getURI() != null
                ? (URI) c.getAddress().getURI().clone() : (URI) fallback.getURI().clone();
    }

    private ContentTypeHeader contentTypeHeader(String value) throws Exception {
        String[] parts = value.split("/", 2);
        return headerFactory.createContentTypeHeader(parts[0].trim(), parts.length > 1 ? parts[1].trim() : "");
    }

    private void sendAck(String callId) throws Exception {
        DialogRegistry.Dialog dialog = dialogs.find(callId);
        if (dialog == null) {
            LOG.warn("[sip-out] no dialog state for callId={} — cannot ACK", callId);
            return;
        }
        // The 2xx to our INVITE, never a 200 to PRACK / UPDATE / BYE. A non-2xx final is ACKed by the
        // transaction layer (§17.1.1.3).
        SIPResponse response = dialog.invite2xxToAck();
        if (response == null) {
            LOG.warn("[sip-out] callId={} has no 2xx to INVITE to ACK", callId);
            return;
        }
        SipLeg leg = dialog.ackLeg(response);
        // ACK for a 2xx: new transaction, CSeq number of the INVITE with
        // method ACK, request-URI from the response Contact.
        ContactHeader contact = (ContactHeader) response.getHeader(ContactHeader.NAME);
        URI requestUri = contact != null && contact.getAddress() != null
                ? (URI) contact.getAddress().getURI().clone()
                : (URI) ((ToHeader) response.getHeader(ToHeader.NAME)).getAddress().getURI().clone();
        CallIdHeader callIdHeader = headerFactory.createCallIdHeader(callId);
        CSeqHeader inviteCseq = (CSeqHeader) response.getHeader(CSeqHeader.NAME);
        CSeqHeader cseq = headerFactory.createCSeqHeader(
                inviteCseq != null ? inviteCseq.getSeqNumber() : 1L, Request.ACK);
        FromHeader from = (FromHeader) response.getHeader(FromHeader.NAME);
        ToHeader to = (ToHeader) response.getHeader(ToHeader.NAME);
        MaxForwardsHeader maxForwards = headerFactory.createMaxForwardsHeader(70);
        List<ViaHeader> vias = new ArrayList<>(1);
        InetSocketAddress ackPeer = legPeer(dialog, leg);
        String ackTransport = legTransport(dialog, leg);
        vias.add(localVia(ackTransport));

        SIPRequest ack = (SIPRequest) messageFactory.createRequest(
                requestUri, Request.ACK, callIdHeader, cseq, from, to, vias, maxForwards);
        for (String route : leg == SipLeg.FAR ? dialog.farRouteSet() : dialog.nearRouteSet()) {
            ack.addHeader(headerFactory.createHeader("Route", route));
        }
        DialogRegistry.SentMessage sent = transmit(ack, ackTransport, ackPeer);
        if (sent != null) {
            dialogs.recordAck(callId, response, sent);
        }
    }

    /**
     * RFC 3261 §9.1: CANCEL copies the far-leg INVITE's branch, CSeq number
     * and Request-URI. It may only go out after a provisional response to
     * that INVITE — otherwise it is deferred until one arrives, and it is
     * never sent once a final response exists.
     */
    private void sendCancel(String callId) throws Exception {
        DialogRegistry.Dialog dialog = dialogs.find(callId);
        if (dialog == null) {
            LOG.warn("[sip-out] no dialog state for callId={} — cannot CANCEL", callId);
            return;
        }
        SIPRequest invite = dialog.farInvite();
        if (invite == null) {
            LOG.warn("[sip-out] callId={} has no far-leg INVITE to CANCEL", callId);
            return;
        }
        if (dialog.farFinalReceived()) {
            dialog.setCancelPending(false);
            LOG.debug("[sip-out] callId={} — final response already received, CANCEL suppressed",
                    callId);
            return;
        }
        if (!dialog.farProvisionalReceived()) {
            dialog.setCancelPending(true);
            LOG.debug("[sip-out] callId={} — CANCEL deferred until a provisional response", callId);
            return;
        }
        transmitCancel(dialog, invite);
    }

    /** Flush a CANCEL deferred by {@link #sendCancel} when a 1xx finally arrives. */
    public void maybeSendPendingCancel(String callId) {
        DialogRegistry.Dialog dialog = dialogs.find(callId);
        if (dialog == null || !dialog.cancelPending()) {
            return;
        }
        SIPRequest invite = dialog.farInvite();
        if (invite == null || !dialog.farProvisionalReceived() || dialog.farFinalReceived()) {
            return;
        }
        try {
            transmitCancel(dialog, invite);
        } catch (Exception e) {
            LOG.warn("[sip-out] deferred CANCEL failed callId={}: {}", callId, e.toString());
        }
    }

    private void transmitCancel(DialogRegistry.Dialog dialog, SIPRequest invite) throws Exception {
        dialog.setCancelPending(false);
        SIPRequest cancel = invite.createCancelRequest();
        cancel.removeHeader("Require");
        cancel.removeHeader("Proxy-Require");
        transmit(cancel, dialog.remoteTransport(), dialog.remotePeer());
        ClientTransactions ctx = clientTransactions;
        if (ctx != null) {
            ctx.cancelled(invite);
        }
    }

    // ── in-dialog PRACK / UPDATE / INFO / re-INVITE ─────────────────

    /** RFC 3262 §4: acknowledge a reliable provisional of the far leg. RAck = its RSeq + CSeq. */
    private void sendPrack(SendPrack cmd) throws Exception {
        DialogRegistry.Dialog dialog = dialogs.find(cmd.callId());
        if (dialog == null) {
            LOG.warn("[sip-out] no dialog state for callId={} — cannot PRACK", cmd.callId());
            return;
        }
        SIPResponse provisional = dialog.reliableProvisional(cmd.rseq());
        if (provisional == null) {
            LOG.warn("[sip-out] callId={} has no reliable provisional with RSeq {} to PRACK", cmd.callId(), cmd.rseq());
            return;
        }
        SIPRequest prack = buildDialogRequest(dialog, SipLeg.FAR, Request.PRACK, "application/sdp", cmd.sdp());
        if (prack == null) {
            return;
        }
        prack.setHeader(headerFactory.createRAckHeader(
                ((RSeqHeader) provisional.getHeader(RSeqHeader.NAME)).getSequenceNumber(),
                (int) provisional.getCSeq().getSeqNumber(), provisional.getCSeq().getMethod()));
        transmit(prack, dialog.remoteTransport(), dialog.remotePeer());
    }

    /**
     * UPDATE / INFO / re-INVITE on one leg. {@code leg == null}: the side opposite to the pending request of the
     * same method (a relay), else the far leg.
     */
    private boolean sendDialogRequest(String callId, String method, String contentType, String body,
                                   Map<String, String> headers, SipLeg leg) throws Exception {
        DialogRegistry.Dialog dialog = dialogs.find(callId);
        if (dialog == null) {
            LOG.warn("[sip-out] no dialog state for callId={} — cannot send {}", callId, method);
            return false;
        }
        SipLeg side = leg;
        if (side == null) {
            DialogRegistry.Inbound in = dialog.inbound(method);
            side = in != null && !in.answered() ? opposite(in.leg()) : SipLeg.FAR;
        }
        SIPRequest request = buildDialogRequest(dialog, side, method, contentType, body);
        if (request == null) {
            // buildDialogRequest logged the reason (with the dialog's tags); the caller surfaces the failure.
            return false;
        }
        if (headers != null) {
            for (var e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    setHeader(request, e.getKey(), e.getValue());
                }
            }
        }
        if (side == SipLeg.FAR && Request.INVITE.equals(method)) {
            dialog.recordFarInvite(request);
        }
        transmit(request, legTransport(dialog, side), legPeer(dialog, side));
        return true;
    }

    // ── out-of-dialog MESSAGE ──────────────────────────────────────

    private void sendMessage(SendMessage cmd) throws Exception {
        URI requestUri = addressFactory.createURI(cmd.toUri());
        if (!(requestUri instanceof SipURI target)) {
            LOG.warn("[sip-out] SendMessage target is not a SIP URI: {}", cmd.toUri());
            return;
        }
        String transport = target.getTransportParam() != null
                ? target.getTransportParam().toUpperCase(Locale.ROOT) : "UDP";

        Address toAddress = addressFactory.createAddress(requestUri);
        Address fromAddress = addressFactory.createAddress(
                addressFactory.createURI(cmd.fromUri()));

        CallIdHeader callIdHeader = headerFactory.createCallIdHeader(cmd.callId());
        CSeqHeader cseq = headerFactory.createCSeqHeader(1L, Request.MESSAGE);
        FromHeader from = headerFactory.createFromHeader(fromAddress, newTag());
        ToHeader to = headerFactory.createToHeader(toAddress, null);
        MaxForwardsHeader maxForwards = headerFactory.createMaxForwardsHeader(70);
        List<ViaHeader> vias = new ArrayList<>(1);
        vias.add(localVia(transport));

        SIPRequest message;
        String body = cmd.body() == null ? "" : cmd.body();
        String ctRaw = cmd.contentType() == null || cmd.contentType().isBlank()
                ? "text/plain" : cmd.contentType();
        String[] ctParts = ctRaw.split("/", 2);
        String ctType = ctParts[0];
        String ctSub = ctParts.length > 1 ? ctParts[1] : "plain";
        // subtype may carry +suffix (e.g. vnd.3gpp.ussd+xml)
        ContentTypeHeader ct = headerFactory.createContentTypeHeader(ctType, ctSub);
        if (!body.isEmpty()) {
            message = (SIPRequest) messageFactory.createRequest(requestUri, Request.MESSAGE,
                    callIdHeader, cseq, from, to, vias, maxForwards, ct,
                    body.getBytes(StandardCharsets.UTF_8));
        } else {
            message = (SIPRequest) messageFactory.createRequest(requestUri, Request.MESSAGE,
                    callIdHeader, cseq, from, to, vias, maxForwards);
        }
        message.setHeader(localContact(transport));

        int port = target.getPort() > 0 ? target.getPort() : 5060;
        InetSocketAddress peer =
                new InetSocketAddress(InetAddress.getByName(target.getHost()), port);
        transmit(message, transport, peer);
    }

    // ── out-of-dialog INVITE ───────────────────────────────────────

    private void sendInvite(SendInvite cmd) throws Exception {
        DialogRegistry.Dialog dialog = dialogs.find(cmd.callId());
        DialogRegistry.Inbound offer = dialog == null ? null : dialog.inbound(Request.INVITE);
        if (offer != null && !offer.answered() && offer.request().getToTag() != null && dialog.farConfirmed()) {
            // The INVITE being relayed is a re-INVITE (§14): it stays inside the other leg's dialog. A new INVITE
            // with the same Call-ID would open a second call at the far end.
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            allowed(cmd.extensionHeaders()).forEach((k, v) -> headers.put(k, String.join(", ", v)));
            headers.remove("Route");
            sendDialogRequest(cmd.callId(), Request.INVITE, "application/sdp", cmd.sdp(), headers, opposite(offer.leg()));
            return;
        }
        URI requestUri = addressFactory.createURI(cmd.toUri());
        if (!(requestUri instanceof SipURI)) {
            LOG.warn("[sip-out] SendInvite target is not a SIP URI: {}", cmd.toUri());
            return;
        }
        String hop = cmd.nextHopUri() != null ? cmd.nextHopUri() : cmd.toUri();
        URI hopUri = addressFactory.createURI(hop);
        if (!(hopUri instanceof SipURI target)) {
            LOG.warn("[sip-out] SendInvite next hop is not a SIP URI: {}", hop);
            return;
        }
        String transport = target.getTransportParam() != null
                ? target.getTransportParam().toUpperCase(Locale.ROOT) : "UDP";

        String fromSip = normalizeSipUri(cmd.fromUri());
        Address toAddress = addressFactory.createAddress(requestUri);
        Address fromAddress = addressFactory.createAddress(addressFactory.createURI(fromSip));

        CallIdHeader callIdHeader = headerFactory.createCallIdHeader(cmd.callId());
        CSeqHeader cseq = headerFactory.createCSeqHeader(1L, Request.INVITE);
        FromHeader from = headerFactory.createFromHeader(fromAddress, newTag());
        ToHeader to = headerFactory.createToHeader(toAddress, null);
        MaxForwardsHeader maxForwards = headerFactory.createMaxForwardsHeader(70);
        List<ViaHeader> vias = new ArrayList<>(1);
        vias.add(localVia(transport));

        SIPRequest invite;
        if (cmd.sdp() != null && !cmd.sdp().isEmpty()) {
            ContentTypeHeader ct = headerFactory.createContentTypeHeader("application", "sdp");
            invite = (SIPRequest) messageFactory.createRequest(requestUri, Request.INVITE,
                    callIdHeader, cseq, from, to, vias, maxForwards, ct,
                    cmd.sdp().getBytes(StandardCharsets.UTF_8));
        } else {
            invite = (SIPRequest) messageFactory.createRequest(requestUri, Request.INVITE,
                    callIdHeader, cseq, from, to, vias, maxForwards);
        }
        invite.setHeader(localContact(transport));
        applyWhitelistedExtensionHeaders(invite, cmd.extensionHeaders());

        int port = target.getPort() > 0 ? target.getPort() : 5060;
        InetSocketAddress peer =
                new InetSocketAddress(InetAddress.getByName(target.getHost()), port);
        // Recorded before it leaves: the far end's 1xx can arrive before transmit() returns.
        dialogs.recordRemotePeer(cmd.callId(), peer, transport);
        if (dialog != null) {
            dialog.recordFarInvite(invite);
        }
        transmit(invite, transport, peer);
    }

    // ── out-of-dialog REGISTER (Mw) ────────────────────────────────

    private boolean sendRegister(SendRegister cmd) throws Exception {
        URI requestUri = addressFactory.createURI(cmd.requestUri());
        if (!(requestUri instanceof SipURI target)) {
            LOG.warn("[sip-out] SendRegister requestUri is not a SIP URI: {}", cmd.requestUri());
            return false;
        }
        String transport = target.getTransportParam() != null
                ? target.getTransportParam().toUpperCase(Locale.ROOT) : "UDP";

        String fromSip = normalizeSipUri(cmd.fromUri());
        String toSip = normalizeSipUri(cmd.toUri());
        Address toAddress = addressFactory.createAddress(addressFactory.createURI(toSip));
        Address fromAddress = addressFactory.createAddress(addressFactory.createURI(fromSip));

        CallIdHeader callIdHeader = headerFactory.createCallIdHeader(cmd.callId());
        // RFC 3261 §10.2: CSeq grows with every REGISTER of a Call-ID. A relayed one keeps the UA's number.
        DialogRegistry.Dialog dialog = dialogs.find(cmd.callId());
        DialogRegistry.Inbound received = dialog == null ? null : dialog.inbound(Request.REGISTER);
        long number = received == null ? 1L : received.request().getCSeq().getSeqNumber();
        CSeqHeader cseq = headerFactory.createCSeqHeader(number, Request.REGISTER);
        FromHeader from = headerFactory.createFromHeader(fromAddress, newTag());
        ToHeader to = headerFactory.createToHeader(toAddress, null);
        MaxForwardsHeader maxForwards = headerFactory.createMaxForwardsHeader(70);
        List<ViaHeader> vias = new ArrayList<>(1);
        vias.add(localVia(transport));

        SIPRequest register = (SIPRequest) messageFactory.createRequest(
                requestUri, Request.REGISTER, callIdHeader, cseq, from, to, vias, maxForwards);

        if (cmd.contactUri() != null && !cmd.contactUri().isBlank()) {
            String contactSip = normalizeSipUri(cmd.contactUri());
            ContactHeader contact = headerFactory.createContactHeader(
                    addressFactory.createAddress(addressFactory.createURI(contactSip)));
            register.setHeader(contact);
        }
        ExpiresHeader expires = headerFactory.createExpiresHeader(cmd.expires());
        register.setHeader(expires);
        applyWhitelistedExtensionHeaders(register, cmd.extensionHeaders());
        // RFC 3329 §2.2 / TS 24.229 §5.2.2.1 step 4B: the P-CSCF removes the UE's value and inserts
        // its own on the forwarded REGISTER. A requested rewrite that cannot be done is not silently
        // skipped: the REGISTER is not sent with the UE's (untrusted) value.
        if (cmd.integrityProtected() != null && !rewriteIntegrityProtected(register, cmd.integrityProtected())) {
            return false;
        }

        int port = target.getPort() > 0 ? target.getPort() : 5060;
        InetSocketAddress peer =
                new InetSocketAddress(InetAddress.getByName(target.getHost()), port);
        transmit(register, transport, peer);
        dialogs.recordRemotePeer(cmd.callId(), peer, transport);
        return true;
    }

    /**
     * Set or remove the {@code integrity-protected} parameter of the outbound REGISTER's
     * Authorization header field (RFC 3329 §2.2). An empty value removes it.
     */
    private boolean rewriteIntegrityProtected(SIPRequest register, String value) {
        javax.sip.header.Header header = register.getHeader(AuthorizationHeader.NAME);
        if (!(header instanceof javax.sip.header.Parameters parameters)) {
            LOG.warn("[sip-out] integrity-protected rewrite requested but the outbound REGISTER "
                    + "has no Authorization header callId={}",
                    register.getCallId() != null ? register.getCallId().getCallId() : "?");
            return false;
        }
        if (value.isEmpty()) {
            parameters.removeParameter(ImsSipHeaderNames.INTEGRITY_PROTECTED);
            return true;
        }
        try {
            parameters.setParameter(ImsSipHeaderNames.INTEGRITY_PROTECTED, value);
            return true;
        } catch (ParseException e) {
            LOG.warn("[sip-out] integrity-protected value rejected: {}", e.toString());
            return false;
        }
    }

    // ── in-dialog NOTIFY / SUBSCRIBE (RFC 6665) ────────────────────

    /**
     * RFC 6665 §4.2.1.2 / §4.2.2: NOTIFY on the subscription dialog an inbound SUBSCRIBE created.
     * The 200 (OK) to that SUBSCRIBE is the SBB's ({@code SendResponse}); this only emits the
     * notification, in the same dialog (same Call-ID, both tags, Event).
     */
    private boolean sendNotify(SendNotify cmd) throws Exception {
        if (cmd.eventType().isEmpty() || cmd.subscriptionState().isEmpty()) {
            LOG.warn("[sip-out] SendNotify needs an Event and a Subscription-State (RFC 6665 §4.2.2) callId={}",
                    cmd.callId());
            return false;
        }
        DialogRegistry.Dialog dialog = dialogs.find(cmd.callId());
        if (dialog == null || dialog.inbound(Request.SUBSCRIBE) == null) {
            LOG.warn("[sip-out] no subscription dialog for callId={} — cannot send NOTIFY", cmd.callId());
            return false;
        }
        if (!cmd.body().isEmpty() && cmd.contentType().isEmpty()) {
            LOG.warn("[sip-out] SendNotify carries a body without a Content-Type callId={}", cmd.callId());
            return false;
        }
        SIPRequest notify = buildDialogRequest(dialog, SipLeg.NEAR, Request.NOTIFY,
                cmd.contentType().isEmpty() ? null : cmd.contentType(), cmd.body());
        if (notify == null) {
            return false;
        }
        setHeader(notify, "Event", cmd.eventType());
        setHeader(notify, "Subscription-State", cmd.subscriptionState());
        transmit(notify, legTransport(dialog, SipLeg.NEAR), legPeer(dialog, SipLeg.NEAR));
        return true;
    }

    /**
     * RFC 6665 §4.1.2.2 / §4.1.2.3: in-dialog SUBSCRIBE on a subscription this RA is the
     * subscriber of (its dialog was learned from an inbound NOTIFY). {@code expires > 0} refreshes,
     * {@code expires == 0} unsubscribes.
     */
    private boolean sendSubscribe(SendSubscribe cmd) throws Exception {
        if (cmd.eventType().isEmpty()) {
            LOG.warn("[sip-out] SendSubscribe needs an Event callId={}", cmd.callId());
            return false;
        }
        DialogRegistry.Dialog dialog = dialogs.find(cmd.callId());
        if (dialog == null || dialog.inbound(Request.NOTIFY) == null) {
            LOG.warn("[sip-out] no subscription dialog for callId={} — cannot refresh SUBSCRIBE",
                    cmd.callId());
            return false;
        }
        SIPRequest subscribe = buildDialogRequest(dialog, SipLeg.NEAR, Request.SUBSCRIBE, null, null);
        if (subscribe == null) {
            return false;
        }
        setHeader(subscribe, "Event", cmd.eventType());
        setHeader(subscribe, "Expires", Integer.toString(cmd.expires()));
        for (String accept : cmd.acceptHeaders()) {
            addHeaders(subscribe, "Accept", accept);
        }
        transmit(subscribe, legTransport(dialog, SipLeg.NEAR), legPeer(dialog, SipLeg.NEAR));
        return true;
    }

    /**
     * Strip {@code From:}/{@code <…>} / {@code ;tag=} so {@code createURI} accepts the value.
     */
    static String normalizeSipUri(String raw) {
        if (raw == null || raw.isBlank()) {
            return "sip:anonymous@localhost";
        }
        String s = raw.trim();
        if (s.regionMatches(true, 0, "From:", 0, 5)
                || s.regionMatches(true, 0, "To:", 0, 3)
                || s.regionMatches(true, 0, "Contact:", 0, 8)) {
            int c = s.indexOf(':');
            s = s.substring(c + 1).trim();
        }
        int lt = s.indexOf('<');
        int gt = s.indexOf('>');
        if (lt >= 0 && gt > lt) {
            s = s.substring(lt + 1, gt).trim();
        }
        int tag = indexOfIgnoreCase(s, ";tag=");
        if (tag > 0) {
            s = s.substring(0, tag).trim();
        }
        if (!s.regionMatches(true, 0, "sip:", 0, 4)
                && !s.regionMatches(true, 0, "sips:", 0, 5)) {
            s = "sip:" + s;
        }
        return s;
    }

    /** Replace a header by a relayed value, which may be a list ({@code Allow: INVITE, ACK, BYE}, RFC 3261 §7.3.1). */
    private static void setHeader(SIPMessage message, String name, String value) {
        message.removeHeader(name);
        addHeaders(message, name, value);
    }

    /**
     * Add a relayed header, one line or a list. A value that cannot be parsed is left out: a relay that fails on
     * one header would leave the other side without any answer.
     */
    private static void addHeaders(SIPMessage message, String name, String value) {
        addHeaders(message, name, value, false);
    }

    /**
     * @param keepRawOnParseError for an explicitly whitelisted IMS header, a typed parser that is stricter than
     *        the header's ABNF must not silently delete the value: it is kept as an extension header. Example:
     *        {@code PChargingVectorParser} rejects {@code icid-value="w34"@ims.lab} (RFC 7315 §5.6 quoted
     *        string), which a P-CSCF must forward. The reason is logged at WARN either way.
     */
    private static void addHeaders(SIPMessage message, String name, String value, boolean keepRawOnParseError) {
        try {
            gov.nist.javax.sip.header.SIPHeader parsed =
                    gov.nist.javax.sip.parser.ParserFactory.createParser(name + ": " + value + "\n").parse();
            if (parsed instanceof gov.nist.javax.sip.header.SIPHeaderList<?> list) {
                for (Object h : list) {
                    message.addHeader((javax.sip.header.Header) h);
                }
            } else {
                message.addHeader(parsed);
            }
        } catch (ParseException | RuntimeException e) {
            LOG.warn("[sip-out] header {} cannot be relayed by the typed parser: {}", name, e.toString());
            if (!keepRawOnParseError) {
                return;
            }
            gov.nist.javax.sip.header.ExtensionHeaderImpl raw =
                    new gov.nist.javax.sip.header.ExtensionHeaderImpl(name);
            raw.setValue(value);
            message.addHeader(raw);
        }
    }

    private static int indexOfIgnoreCase(String hay, String needle) {
        return hay.toLowerCase(Locale.ROOT).indexOf(needle.toLowerCase(Locale.ROOT));
    }

    /**
     * Copy only IMS whitelist headers onto outbound INVITE/REGISTER.
     * Arbitrary headers are dropped (anti-spoof).
     */
    private void applyWhitelistedExtensionHeaders(SIPRequest request,
                                                  Map<String, List<String>> headers) {
        for (var entry : allowed(headers).entrySet()) {
            for (String value : entry.getValue()) {
                try {
                    addHeaders(request, entry.getKey(), value, true);
                } catch (Exception e) {
                    LOG.debug("[sip-out] skip extension header {}: {}", entry.getKey(), e.getMessage());
                }
            }
        }
    }

    /** The whitelisted, non-blank extension headers. */
    private static Map<String, List<String>> allowed(Map<String, List<String>> headers) {
        Map<String, List<String>> out = new java.util.LinkedHashMap<>();
        if (headers == null) {
            return out;
        }
        Set<String> allow = new HashSet<>(ImsSipHeaderNames.INVITE_PRESERVE);
        allow.addAll(ImsSipHeaderNames.REGISTER_PRESERVE);
        headers.forEach((name, values) -> {
            if (name != null && allow.contains(name) && values != null) {
                List<String> kept = values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).toList();
                if (!kept.isEmpty()) {
                    out.put(name, kept);
                }
            }
        });
        return out;
    }

    // ── wire helpers ───────────────────────────────────────────────

    /** Encode + send; returns what went on the wire, or {@code null} when nothing was sent. */
    private DialogRegistry.SentMessage transmit(SIPMessage message, String transport, InetSocketAddress peer)
            throws Exception {
        if (peer == null) {
            LOG.warn("[sip-out] no peer address for callId={} — dropping {}",
                    message.getCallId() != null ? message.getCallId().getCallId() : "?",
                    message.getFirstLine() == null ? "?" : message.getFirstLine().trim());
            return null;
        }
        String proto = transport != null ? transport.toUpperCase(Locale.ROOT) : "UDP";
        SipTransport sipTransport = transports.get(proto);
        if (sipTransport == null) {
            // Fall back to any running transport rather than silently dropping.
            sipTransport = transports.values().stream().findFirst().orElse(null);
        }
        if (sipTransport == null) {
            LOG.error("[sip-out] no transport available for {} — dropping", proto);
            return null;
        }
        byte[] wire = message.encodeAsBytes(proto);
        if (sipTransport.send(wire, peer)) {
            LOG.debug("[sip-out] {} {} bytes → {} via {}",
                    message.getFirstLine() == null ? "?" : message.getFirstLine().trim(),
                    wire.length, peer, proto);
            DialogRegistry.SentMessage sent = new DialogRegistry.SentMessage(wire, peer, proto);
            ClientTransactions ctx = clientTransactions;
            if (ctx != null && message instanceof SIPRequest request) {
                ctx.start(request, sent);
            }
            return sent;
        }
        return null;
    }

    /** Re-send bytes recorded earlier (retransmission answered by the RA). */
    public void retransmit(DialogRegistry.SentMessage sent) {
        if (sent == null) {
            return;
        }
        SipTransport t = transports.get(sent.transport());
        if (t == null) {
            t = transports.values().stream().findFirst().orElse(null);
        }
        if (t != null) {
            t.send(sent.wire(), sent.peer());
        }
    }

    private ViaHeader localVia(String transport) throws Exception {
        String proto = transport != null ? transport.toUpperCase(Locale.ROOT) : "UDP";
        ViaHeader via = headerFactory.createViaHeader(
                localHost(), localPort(proto), proto, "z9hG4bK-" + newTag());
        return via;
    }

    private ContactHeader localContact(String transport) throws Exception {
        String proto = transport != null ? transport.toUpperCase(Locale.ROOT) : "UDP";
        SipURI uri = addressFactory.createSipURI(config.contactUser(), localHost());
        uri.setPort(localPort(proto));
        if (!"UDP".equals(proto)) {
            uri.setTransportParam(proto.toLowerCase(Locale.ROOT));
        }
        return headerFactory.createContactHeader(addressFactory.createAddress(uri));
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

    private static boolean needsContact(String method) {
        return Request.INVITE.equals(method) || Request.UPDATE.equals(method) || Request.SUBSCRIBE.equals(method)
                || Request.REFER.equals(method); // not REGISTER: its Contact lists the bindings (RFC 3261 §10.3)
    }

    private String localTag(String callId) {
        // The near-leg local tag is owned by the dialog (§12.1.1) so exportPortable and every response share one
        // tag per dialog, and a restored dialog keeps the checkpointed tag (P1-9). The map only covers the rare
        // transaction-layer responses with no dialog (e.g. 481 to an unmatched CANCEL).
        DialogRegistry.Dialog d = dialogs.find(callId);
        if (d != null) {
            return d.nearLocalTag();
        }
        return localTags.computeIfAbsent(callId, id -> newTag());
    }

    private static String newTag() {
        return Long.toHexString(ThreadLocalRandom.current().nextLong() & 0x7fffffffffffffffL);
    }
}
