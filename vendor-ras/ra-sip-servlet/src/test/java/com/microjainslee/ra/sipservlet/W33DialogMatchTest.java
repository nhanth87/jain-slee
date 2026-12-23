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
import com.microjainslee.ra.sipservlet.command.SendReinvite;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * RFC 3261 §12: a dialog is identified by Call-ID + both tags, never Call-ID alone.
 *
 * <p>P1-45 / P1-9 / W33: stale dialogs must not answer or absorb messages that belong to a
 * different dialog attempt that reuses the same Call-ID.</p>
 */
public class W33DialogMatchTest {

    private static final String CALL_ID = "reuse-1@10.0.0.9";
    private static final InetSocketAddress PEER = new InetSocketAddress("127.0.0.1", 45061);
    private static final InetSocketAddress TRUNK = new InetSocketAddress("127.0.0.1", 5062);

    private static final class RecordingBootstrapPort implements RaBootstrapPort {
        final List<SleeEvent> firedEvents = new ArrayList<>();
        final List<String> endedActivities = new ArrayList<>();
        @Override public ActivityHandle createActivityHandle(String id) { return () -> id; }
        @Override public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) { firedEvents.add(event); }
        @Override public void endActivity(ActivityHandle handle) { endedActivities.add(handle.getId()); }
    }

    private SipServletResourceAdaptor ra;
    private RecordingBootstrapPort bootstrap;

    @Before
    public void setUp() {
        ra = new SipServletResourceAdaptor();
        bootstrap = new RecordingBootstrapPort();
        SipRaConfig config = new SipRaConfig();
        config.setUdpPort(0);
        config.setTcpPort(0);
        config.setSctpPort(0);
        config.setTlsPort(0);
        config.setDnsEnabled(false);
        ra.setConfig(config);
        ra.setBootstrapPort(bootstrap);
        ra.raConfigure();
        ra.raActive();
    }

    @After
    public void tearDown() { ra.raUnconfigure(); }

    /**
     * (a) Same Call-ID INVITE after a failed/terminated call starts a fresh dialog.
     * The old dialog (kept after a non-2xx INVITE final response, which does not auto-terminate)
     * must not answer the new INVITE. RFC 3261 §12: dialog identity is Call-ID + both tags;
     * an initial INVITE (no To tag) opens a new dialog.
     */
    @Test
    public void sameCallIdInitialInviteAfterFailedInviteStartsFreshDialog() {
        ra.onRawMessage(invite("lct1", "sip:alice@10.0.0.9:5060", null), PEER, "UDP");
        assertNotNull(ra.dialogRegistry().find(CALL_ID));
        // Far end rejects the INVITE; RA keeps dialog (INVITE 3xx-6xx is not auto-terminated).
        ra.onRawMessage(response487(), TRUNK, "UDP");
        assertNotNull("stale dialog still kept after 487 (precondition)", ra.dialogRegistry().find(CALL_ID));

        // New call attempt reuses the same Call-ID (broken peer / reuse). No To tag => initial INVITE.
        ra.onRawMessage(invite("lct2", "sip:bob@10.0.0.9:5060", "sip:bob@10.0.0.9:5060", "z9hG4bKlc1-NEW"), PEER, "UDP");

        var dialog = ra.dialogRegistry().find(CALL_ID);
        assertNotNull(dialog);
        // Fresh dialog must reflect the NEW request, not the stale one.
        assertEquals("new From tag must be the fresh INVITE's tag", "lct2", dialog.nearRemoteTag());
        assertEquals("fresh INVITE is the last request",
                "lct2", dialog.lastRequest().getFromTag());
        assertTrue("contact must come from the new INVITE",
                dialog.lastRequest().getHeader("Contact").toString().contains("bob@10.0.0.9:5060"));
        // The stale far-leg 487 must not have bound the new dialog to the old far transaction.
        assertNull("fresh dialog must not inherit old far dialog response", dialog.farDialogResponse());
    }

    /**
     * (a, end-to-end cleanup) Same Call-ID INVITE after BYE/200 termination starts a fresh dialog.
     */
    @Test
    public void sameCallIdInitialInviteAfterByeTerminationStartsFreshDialog() {
        ra.onRawMessage(invite("lct1", "sip:alice@10.0.0.9:5060", null), PEER, "UDP");
        ra.onRawMessage(bye("lct1", "gwtag", 2), PEER, "UDP");
        ra.sendOutboundLocal(new SendResponse(CALL_ID, 200, "OK"));
        assertNull("dialog removed after BYE 200", ra.dialogRegistry().find(CALL_ID));

        ra.onRawMessage(invite("lct2", "sip:bob@10.0.0.9:5060", "sip:bob@10.0.0.9:5060", "z9hG4bKlc1-NEW"), PEER, "UDP");
        var dialog = ra.dialogRegistry().find(CALL_ID);
        assertNotNull(dialog);
        assertEquals("lct2", dialog.nearRemoteTag());
        assertTrue(dialog.lastRequest().getHeader("Contact").toString().contains("bob@10.0.0.9:5060"));
    }

    /**
     * (b) In-dialog request with wrong remote tag is not matched to the dialog.
     * RFC 3261 §12.2.2: "To match a request to a dialog, the remote-tag and local-tag are compared".
     */
    @Test
    public void inDialogRequestWithWrongRemoteTagGets481() {
        ra.onRawMessage(invite("lct1", "sip:alice@10.0.0.9:5060", null), PEER, "UDP");
        // Establish the near local tag as the sender would (generates/caches it on the dialog).
        String localTag = ra.dialogRegistry().find(CALL_ID).nearLocalTag();
        int before = bootstrap.firedEvents.size();

        // In-dialog BYE carrying our local To-tag but a WRONG From-tag (not the UA's remote tag).
        ra.onRawMessage(bye("WRONG", localTag, 2), PEER, "UDP");

        // Must not be delivered as a matched in-dialog BYE; dialog must remain.
        assertEquals("mismatched-tag BYE must not be fired as dialog event", before, bootstrap.firedEvents.size());
        assertNotNull("original dialog must survive", ra.dialogRegistry().find(CALL_ID));
        assertEquals("lct1", ra.dialogRegistry().find(CALL_ID).nearRemoteTag());
    }

    /**
     * (c) Response with mismatched To tag does not complete the dialog transaction.
     * RFC 3261 §12.2.1.2: a UAC discards responses whose dialog identifiers do not match.
     *
     * <p>Near-leg response perspective: the response's From tag identifies the near leg's remote tag but the
     * To tag does not match this dialog's local tag — it must be ignored, not recorded as completing state.</p>
     */
    @Test
    public void responseWithMismatchedToTagDoesNotCompleteTransaction() {
        ra.onRawMessage(invite("lct1", "sip:alice@10.0.0.9:5060", null), PEER, "UDP");
        // Fix the near local tag as UAS would after answering (RFC 3261 §12.1.1).
        String localTag = ra.dialogRegistry().find(CALL_ID).nearLocalTag();
        int before = bootstrap.firedEvents.size();
        // Response claims the near leg (From = UA tag) but carries a foreign To-tag.
        ra.onRawMessage(response("lct1", "WRONG-TO-TAG", 200, "OK"), TRUNK, "UDP");

        var dialog = ra.dialogRegistry().find(CALL_ID);
        // No response event delivered to SBB for the wrong dialog.
        long responses = bootstrap.firedEvents.stream().filter(e -> e instanceof SipResponseEvent).count();
        assertEquals("mismatched response must not be fired", 0, responses);
        // Correctly tagged response is still accepted.
        ra.onRawMessage(response("lct1", localTag, 200, "OK"), TRUNK, "UDP");
        long responsesAfter = bootstrap.firedEvents.stream().filter(e -> e instanceof SipResponseEvent).count();
        assertEquals("real 200 must be delivered once", 1, responsesAfter);
    }

    /**
     * (d) Legitimate in-dialog BYE with both tags matching is still accepted.
     * RFC 3261 §12.2.2: matching Call-ID + local tag + remote tag identifies the dialog.
     */
    @Test
    public void legitimateInDialogByeWithBothTagsMatches() {
        ra.onRawMessage(invite("lct1", "sip:alice@10.0.0.9:5060", null), PEER, "UDP");
        String localTag = ra.dialogRegistry().find(CALL_ID).nearLocalTag();
        int before = bootstrap.firedEvents.size();

        ra.onRawMessage(bye("lct1", localTag, 2), PEER, "UDP");

        assertEquals(before + 1, bootstrap.firedEvents.size());
        assertTrue(bootstrap.firedEvents.get(bootstrap.firedEvents.size() - 1)
                instanceof com.microjainslee.ra.sipservlet.events.SipByeEvent);
    }

    /**
     * (2) SendReinvite with no far response must not vanish silently. RFC 3261 §12.1.2/§12.2.1.1/§14.1:
     * no confirmed dialog exists to build a re-INVITE (no remote target/route set/remote tag). The RA must
     * surface a visible failure (WARN is logged by sender) and emit an observable failure event.
     */
    @Test
    public void sendReinviteWithoutFarResponseFailsVisibly() {
        ra.onRawMessage(invite("lct1", "sip:alice@10.0.0.9:5060", null), PEER, "UDP");
        int before = bootstrap.firedEvents.size();

        // No far response was ever received, so there is no established far dialog to re-INVITE.
        ra.sendOutboundLocal(new SendReinvite(CALL_ID, "v=0\r\n"));

        // Must not silently drop: SBB observes a failure response event (local 491, existing event path).
        assertTrue("a failure event must be emitted", bootstrap.firedEvents.size() > before);
        SleeEvent last = bootstrap.firedEvents.get(bootstrap.firedEvents.size() - 1);
        assertTrue("failure must be a SipResponseEvent", last instanceof SipResponseEvent);
        SipResponseEvent failure = (SipResponseEvent) last;
        assertEquals(491, failure.statusCode());
        assertEquals("INVITE", failure.cseqMethod());
    }

    /**
     * (P1-59) A REGISTER 200 whose far From tag is fresh (every outbound REGISTER mints one,
     * {@code NettySipOutboundSender.sendRegister}) must still be delivered to the SBB for relay.
     * RFC 3261 §10.2: "A REGISTER request does not establish a dialog" — dialog-ID tag matching
     * (§12) does not apply to REGISTER responses; they are matched by transaction. Wire shape
     * (p1 run 20261221-182353, frames 5484/5491/5504/5526): far REGISTER 1 From-tag far1 ->
     * 401 (To tagS) -> far REGISTER 2 From-tag far2 -> 200 (From far2, To tagS). The
     * pre-w33 code delivered it; the w33 dialog-tag discard dropped it at the I-CSCF.
     */
    @Test
    public void register200WithFreshFarFromTagIsDelivered() {
        ra.onRawMessage(registerRequest("near1", 1, "z9hG4bKreg1"), PEER, "UDP");
        // Far 401 for the first REGISTER (fresh far From tag, S-CSCF To tag).
        ra.onRawMessage(registerResponse("far1", "tagS", 401, "Unauthorized", 1, "z9hG4bKfarreg1"), TRUNK, "UDP");
        // Sending the near 401 generates the near-leg local tag (NettySipOutboundSender.localTag).
        ra.dialogRegistry().find(CALL_ID).nearLocalTag();
        // Authenticated second REGISTER: fresh near From tag, CSeq 2, no To tag (no dialog).
        ra.onRawMessage(registerRequest("near2", 2, "z9hG4bKreg2"), PEER, "UDP");
        int before = bootstrap.firedEvents.size();

        // Far 200 for the second REGISTER: another fresh far From tag, same S-CSCF To tag.
        ra.onRawMessage(registerResponse("far2", "tagS", 200, "OK", 2, "z9hG4bKfarreg2"), TRUNK, "UDP");

        assertEquals("REGISTER 200 must be delivered for relay, not discarded as dialog mismatch",
                before + 1, bootstrap.firedEvents.size());
        var dialog = ra.dialogRegistry().find(CALL_ID);
        assertNotNull(dialog);
        assertEquals("200 must be recorded as the dialog last response", 200,
                dialog.lastResponse().getStatusCode());
    }

    // ---- helpers ----

    private static byte[] invite(String fromTag, String contactUri, String routeUri) {
        return invite(fromTag, contactUri, routeUri, "z9hG4bKlc1");
    }

    private static byte[] invite(String fromTag, String contactUri, String routeUri, String branch) {
        String route = routeUri == null ? "" : "Route: <" + routeUri + ">\r\n";
        return ("INVITE sip:gw@127.0.0.1:5060 SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=" + branch + "\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:gw@example.com>\r\n"
                + "From: <sip:alice@example.com>;tag=" + fromTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + route
                + "Contact: <" + contactUri + ">\r\n"
                + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] bye(String fromTag, String toTag, int cseq) {
        return ("BYE sip:gw@127.0.0.1:5060 SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bKlc2\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:gw@example.com>;tag=" + toTag + "\r\n"
                + "From: <sip:alice@example.com>;tag=" + fromTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: " + cseq + " BYE\r\n"
                + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] response487() {
        return ("SIP/2.0 487 Request Terminated\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bKfarinv\r\n"
                + "To: <sip:gw@example.com>;tag=fstag487\r\n"
                + "From: <sip:alice@example.com>;tag=lct1\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] registerRequest(String fromTag, int cseq, String branch) {
        return ("REGISTER sip:ims.example SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=" + branch + "\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:alice@ims.example>\r\n"
                + "From: <sip:alice@ims.example>;tag=" + fromTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: " + cseq + " REGISTER\r\n"
                + "Contact: <sip:alice@10.0.0.9:5060>\r\n"
                + "Expires: 600\r\n"
                + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] registerResponse(String fromTag, String toTag, int status, String reason,
                                           int cseq, String branch) {
        return ("SIP/2.0 " + status + " " + reason + "\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=" + branch + "\r\n"
                + "To: <sip:alice@ims.example>;tag=" + toTag + "\r\n"
                + "From: <sip:alice@ims.example>;tag=" + fromTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: " + cseq + " REGISTER\r\n"
                + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] response(String fromTag, String toTag, int status, String reason) {
        return ("SIP/2.0 " + status + " " + reason + "\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bKfarinv\r\n"
                + "To: <sip:gw@example.com>;tag=" + toTag + "\r\n"
                + "From: <sip:alice@example.com>;tag=" + fromTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Contact: <sip:gw@127.0.0.1:5062>\r\n"
                + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }
}
