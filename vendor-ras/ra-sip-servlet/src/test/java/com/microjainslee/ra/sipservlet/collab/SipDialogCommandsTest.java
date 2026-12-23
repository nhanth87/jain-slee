/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.ra.sipservlet.SipRaConfig;
import com.microjainslee.ra.sipservlet.command.SendAck;
import com.microjainslee.ra.sipservlet.command.SendInfo;
import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendPrack;
import com.microjainslee.ra.sipservlet.command.SendReinvite;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SendUpdate;
import com.microjainslee.ra.sipservlet.command.SipLeg;
import com.microjainslee.ra.sipservlet.transport.SipTransport;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import org.junit.Before;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * RFC 3262 / 3311 / 4028 outbound commands: SDP in provisionals, RAck in
 * PRACK, per-leg CSeq, route set / remote target, and 200-to-PRACK isolation.
 */
public class SipDialogCommandsTest {

    private static final String CALL_ID = "dialog-cmds@127.0.0.1";
    private static final InetSocketAddress PEER = new InetSocketAddress("127.0.0.1", 45060);
    private static final InetSocketAddress TRUNK = new InetSocketAddress("127.0.0.1", 5062);

    private static final String INVITE =
            "INVITE sip:gw@127.0.0.1:5060 SIP/2.0\r\n"
            + "Via: SIP/2.0/UDP 10.0.0.1:5060;branch=z9hG4bKnear1\r\n"
            + "Max-Forwards: 70\r\n"
            + "To: <sip:gw@example.com>\r\n"
            + "From: \"Alice\" <sip:alice@example.com>;tag=fromtag1\r\n"
            + "Call-ID: " + CALL_ID + "\r\n"
            + "CSeq: 1 INVITE\r\n"
            + "Contact: <sip:alice@10.0.0.1:5060>\r\n"
            + "Content-Length: 0\r\n\r\n";

    private static final class CapturingTransport implements SipTransport {
        final List<String> sent = new ArrayList<>();
        final List<InetSocketAddress> targets = new ArrayList<>();

        @Override public void start() { }
        @Override public void stop() { }
        @Override public String protocol() { return "UDP"; }

        @Override
        public boolean send(byte[] data, InetSocketAddress target) {
            sent.add(new String(data, StandardCharsets.UTF_8));
            targets.add(target);
            return true;
        }
    }

    private DialogRegistry registry;
    private CapturingTransport transport;
    private NettySipOutboundSender sender;

    @Before
    public void setUp() throws Exception {
        registry = new DialogRegistry();
        transport = new CapturingTransport();
        Map<String, SipTransport> transports = new HashMap<>();
        transports.put("UDP", transport);
        SipRaConfig config = new SipRaConfig();
        config.setHost("127.0.0.1");
        config.setUdpPort(5060);
        sender = new NettySipOutboundSender(config, registry, transports);
        record(INVITE, PEER);
    }

    private void record(String raw, InetSocketAddress peer) throws Exception {
        SIPMessage msg = new StringMsgParser().parseSIPMessage(
                raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
        registry.recordInbound(CALL_ID, () -> CALL_ID, msg, peer, "UDP");
    }

    private void sendFarInvite() {
        sender.send(new SendInvite(CALL_ID, "sip:uas@127.0.0.1:5062",
                "sip:alice@example.com", "v=0\r\n"));
    }

    private static SIPMessage parse(String raw) throws Exception {
        return new StringMsgParser().parseSIPMessage(
                raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
    }

    private static String firstLine(String wire) {
        int idx = wire.indexOf('\r');
        return idx < 0 ? wire : wire.substring(0, idx);
    }

    /** RFC 3261 §8.1.1.3/§12.1.2: the response's From tag echoes the INVITE's From tag (UAC local tag). */
    private String lastSentInviteFromTag() throws Exception {
        for (int i = transport.sent.size() - 1; i >= 0; i--) {
            String s = transport.sent.get(i);
            if (s.startsWith("INVITE ")) {
                SIPMessage m = parse(s);
                return ((javax.sip.header.FromHeader) m.getHeader(javax.sip.header.FromHeader.NAME)).getTag();
            }
        }
        throw new AssertionError("no INVITE sent");
    }

    @Test
    public void provisionalResponseCarriesSdpAndRelayHeaders() {
        String sdp = "v=0\r\no=- 5 5 IN IP4 127.0.0.1\r\n";
        Map<String, String> headers = new HashMap<>();
        headers.put("RSeq", "7");
        headers.put("Require", "100rel");
        headers.put("P-Early-Media", "sendrecv");
        headers.put("Session-Expires", "3600;refresher=uas");
        sender.send(new SendResponse(CALL_ID, 183, "Session Progress", headers, sdp));

        String wire = transport.sent.get(0);
        assertTrue(firstLine(wire), wire.startsWith("SIP/2.0 183 Session Progress"));
        assertTrue(wire.contains("application/sdp"));
        assertTrue(wire.contains("o=- 5 5 IN IP4 127.0.0.1"));
        assertTrue(wire.contains("RSeq: 7"));
        assertTrue(wire.contains("Require: 100rel"));
        assertTrue(wire.contains("P-Early-Media: sendrecv"));
        assertTrue(wire.contains("Session-Expires: 3600;refresher=uas"));
        assertEquals(PEER, transport.targets.get(0));
    }

    @Test
    public void prackUsesRackFromReliableProvisionalAndItsOwnCseq() throws Exception {
        sendFarInvite();
        String sdp = "v=0\r\no=- 6 6 IN IP4 127.0.0.1\r\n";
        String uacTag = lastSentInviteFromTag();
        String far183 = "SIP/2.0 183 Session Progress\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bKfar183\r\n"
                + "To: <sip:uas@127.0.0.1>;tag=uas-tag\r\n"
                + "From: <sip:alice@example.com>;tag=" + uacTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "RSeq: 7\r\n"
                + "Require: 100rel\r\n"
                + "Contact: <sip:uas@127.0.0.1:5062>\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + sdp.length() + "\r\n\r\n" + sdp;
        record(far183, TRUNK);

        sender.send(new SendPrack(CALL_ID, "v=0\r\no=- 7 7 IN IP4 127.0.0.1\r\n"));

        String wire = transport.sent.get(transport.sent.size() - 1);
        assertTrue(firstLine(wire), wire.startsWith("PRACK sip:uas@127.0.0.1:5062 SIP/2.0"));
        assertTrue("RAck must reference the 183's RSeq + CSeq + method", wire.contains("RAck: 7 1 INVITE"));
        assertTrue("PRACK has the far leg's next CSeq", wire.contains("CSeq: 2 PRACK"));
        assertTrue(wire.contains("application/sdp"));
        assertEquals(TRUNK, transport.targets.get(transport.targets.size() - 1));
    }

    @Test
    public void inDialogCommandsUseFarCseqRouteSetAndRemoteTarget() throws Exception {
        sendFarInvite();
        String uacTag = lastSentInviteFromTag();
        String far200 = "SIP/2.0 200 OK\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bKfar200\r\n"
                + "Record-Route: <sip:p1@127.0.0.1;lr>\r\n"
                + "Record-Route: <sip:p2@127.0.0.1;lr>\r\n"
                + "To: <sip:uas@127.0.0.1>;tag=uas-tag\r\n"
                + "From: <sip:alice@example.com>;tag=" + uacTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Contact: <sip:uas-media@127.0.0.1:5099>\r\n"
                + "Content-Length: 0\r\n\r\n";
        record(far200, TRUNK);

        sender.send(new SendUpdate(CALL_ID, "v=0\r\no=- 8 8 IN IP4 127.0.0.1\r\n"));
        String update = transport.sent.get(transport.sent.size() - 1);
        assertTrue(firstLine(update), update.startsWith("UPDATE sip:uas-media@127.0.0.1:5099 SIP/2.0"));
        assertTrue(update.contains("CSeq: 2 UPDATE"));
        assertTrue("UAC route set is the Record-Route list reversed (RFC 3261 §12.1.2)",
                update.contains("Route: <sip:p2@127.0.0.1;lr>,<sip:p1@127.0.0.1;lr>\r\n"));
        assertTrue(update.contains("application/sdp"));

        sender.send(new SendInfo(CALL_ID, "application/dtmf-relay", "Signal=5\r\n"));
        String info = transport.sent.get(transport.sent.size() - 1);
        assertTrue(info.contains("CSeq: 3 INFO"));
        assertTrue(info.contains("application/dtmf-relay"));

        sender.send(new SendReinvite(CALL_ID, "v=0\r\no=- 9 9 IN IP4 127.0.0.1\r\n"));
        String reinvite = transport.sent.get(transport.sent.size() - 1);
        assertTrue(reinvite.contains("CSeq: 4 INVITE"));
        assertTrue(reinvite.contains("Route: <sip:p2@127.0.0.1;lr>"));
    }

    @Test
    public void nearLegCommandUsesItsOwnCseqSequenceAndReversedDirection() {
        sendFarInvite();
        sender.send(new SendUpdate(CALL_ID, "v=0\r\no=- 10 10 IN IP4 127.0.0.1\r\n", SipLeg.NEAR));

        String wire = transport.sent.get(transport.sent.size() - 1);
        assertTrue(firstLine(wire), wire.startsWith("UPDATE sip:alice@10.0.0.1:5060 SIP/2.0"));
        assertTrue("our own sequence toward the UA starts empty (RFC 3261 §12.1.1)", wire.contains("CSeq: 1 UPDATE"));
        assertTrue("From/To reversed for the near leg", wire.matches("(?s).*From:[^\r\n]*gw@example\\.com.*"));
        assertEquals(PEER, transport.targets.get(transport.targets.size() - 1));
    }

    @Test
    public void sessionTimersPassOnOutboundInviteAndResponse() {
        Map<String, List<String>> ext = new HashMap<>();
        ext.put("Session-Expires", List.of("1800;refresher=uas"));
        ext.put("Min-SE", List.of("90"));
        sender.send(new SendInvite("timer-call", "sip:uas@127.0.0.1:5062",
                "sip:alice@example.com", "v=0\r\n", ext));
        String invite = transport.sent.get(transport.sent.size() - 1);
        assertTrue(invite.contains("Session-Expires: 1800;refresher=uas"));
        assertTrue(invite.contains("Min-SE: 90"));

        sender.send(SendResponse.withHeaders(CALL_ID, 200, "OK",
                Map.of("Session-Expires", "1800;refresher=uas", "Min-SE", "90")));
        String response = transport.sent.get(transport.sent.size() - 1);
        assertTrue(response.contains("Session-Expires: 1800;refresher=uas"));
        assertTrue(response.contains("Min-SE: 90"));
        assertFalse(response.contains("X-Evil"));
    }

    @Test
    public void ackTargetsTheInviteResponseNotThe200ToPrack() throws Exception {
        sendFarInvite();
        String sdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n";
        String uacTag = lastSentInviteFromTag();
        record("SIP/2.0 183 Session Progress\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bKfar183\r\n"
                + "To: <sip:uas@127.0.0.1>;tag=uas-tag\r\n"
                + "From: <sip:alice@example.com>;tag=" + uacTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "RSeq: 7\r\n"
                + "Contact: <sip:uas@127.0.0.1:5062>\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + sdp.length() + "\r\n\r\n" + sdp, TRUNK);

        // PRACK is answered first; that 200 must not steer the ACK.
        sender.send(new SendPrack(CALL_ID));
        record("SIP/2.0 200 OK\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bKprack200\r\n"
                + "To: <sip:uas@127.0.0.1>;tag=uas-tag\r\n"
                + "From: <sip:alice@example.com>;tag=" + uacTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: 2 PRACK\r\n"
                + "Contact: <sip:prack-target@127.0.0.1:5044>\r\n"
                + "Content-Length: 0\r\n\r\n", TRUNK);

        int beforeAck = transport.sent.size();
        sender.send(new SendAck(CALL_ID));
        assertEquals("no ACK before the INVITE's final response", beforeAck, transport.sent.size());

        record("SIP/2.0 200 OK\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bKfar200\r\n"
                + "To: <sip:uas@127.0.0.1>;tag=uas-tag\r\n"
                + "From: <sip:alice@example.com>;tag=" + uacTag + "\r\n"
                + "Call-ID: " + CALL_ID + "\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Contact: <sip:invite-target@127.0.0.1:5088>\r\n"
                + "Content-Length: 0\r\n\r\n", TRUNK);

        sender.send(new SendAck(CALL_ID));
        String ack = transport.sent.get(transport.sent.size() - 1);
        assertTrue(firstLine(ack), ack.startsWith("ACK sip:invite-target@127.0.0.1:5088 SIP/2.0"));
        assertTrue("ACK keeps the INVITE CSeq number", ack.contains("CSeq: 1 ACK"));
    }
}
