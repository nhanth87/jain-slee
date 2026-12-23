/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.core.MicroSleeConfiguration;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.ra.sipservlet.command.SendAck;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendCancel;
import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendPrack;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SendUpdate;
import com.microjainslee.ra.sipservlet.command.SipOutboundCommand;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipCancelEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipPrackEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import com.microjainslee.ra.sipservlet.events.SipUpdateEvent;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Whole calls over real UDP sockets: UA (near) — RA + relay SBB — far end. Checks what is on the wire on both legs:
 * tags, CSeq, branch, target, body and which side each message goes to (RFC 3261 §9, §12, §14, §15; RFC 3262; RFC 3311).
 */
public class SipRelayCallFlowTest {

    /** What a CSCF does with a call: pass everything to the other side. */
    public static class RelaySbb implements Sbb, SleeEventHandler {
        static volatile String farUri;

        @InjectRa(name = "sip-servlet-ra")
        private volatile RaCommandPort sipRa;

        public RelaySbb() {
        }

        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            switch (event) {
                case SipInviteEvent e -> send(new SendInvite(e.callId(), farUri, e.fromUri(), e.sdpBody(), e.imsHeaders()));
                case SipCancelEvent e -> send(new SendCancel(e.callId()));
                case SipPrackEvent e -> send(new SendPrack(e.callId(), e.sdpBody(), Long.valueOf(e.rackNumber())));
                case SipUpdateEvent e -> send(new SendUpdate(e.callId(), e.sdpBody()));
                case SipAckEvent e -> send(new SendAck(e.callId()));
                case SipByeEvent e -> send(new SendBye(e.callId()));
                case SipResponseEvent e -> send(SendResponse.relay(e));
                default -> { }
            }
        }

        private void send(SipOutboundCommand c) {
            sipRa.sendCommand(c);
        }
    }

    /** One SIP end: a socket and the last message read. */
    private final class End implements AutoCloseable {
        final DatagramSocket socket;

        End() throws Exception {
            socket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            socket.setSoTimeout(4_000);
        }

        void send(String msg) throws Exception {
            byte[] b = msg.getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(b, b.length, new InetSocketAddress("127.0.0.1", sipPort)));
        }

        String read() throws Exception {
            DatagramPacket in = new DatagramPacket(new byte[8192], 8192);
            socket.receive(in);
            return new String(in.getData(), 0, in.getLength(), StandardCharsets.US_ASCII);
        }

        /** The next message that starts with {@code prefix}; 100 Trying is skipped, anything else fails. */
        String expect(String prefix) throws Exception {
            while (true) {
                String m;
                try {
                    m = read();
                } catch (SocketTimeoutException e) {
                    throw new AssertionError("expected " + prefix + ", nothing arrived");
                }
                if (m.startsWith(prefix)) {
                    return m;
                }
                assertTrue("expected " + prefix + " got:\n" + m, m.startsWith("SIP/2.0 100"));
            }
        }

        void expectSilence() throws Exception {
            socket.setSoTimeout(300);
            try {
                throw new AssertionError("unexpected:\n" + read());
            } catch (SocketTimeoutException ok) {
                socket.setSoTimeout(4_000);
            }
        }

        String contact(String user) {
            return "Contact: <sip:" + user + "@127.0.0.1:" + socket.getLocalPort() + ">\r\n";
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    private static final String OFFER = "v=0\r\no=- 1 1 IN IP4 10.0.0.1\r\n";
    private static final String ANSWER = "v=0\r\no=- 2 2 IN IP4 10.0.0.2\r\n";
    private static final String HOLD = "v=0\r\no=- 1 2 IN IP4 10.0.0.1\r\na=sendonly\r\n";

    private MicroSleeContainer container;
    private SipServletRaEndpoint endpoint;
    private int sipPort;
    private End ua;
    private End far;
    private String callId;

    @Before
    public void setUp() throws Exception {
        try (DatagramSocket probe = new DatagramSocket(0)) {
            sipPort = probe.getLocalPort();
        }
        ua = new End();
        far = new End();
        callId = "flow-" + System.nanoTime();
        RelaySbb.farUri = "sip:bob@127.0.0.1:" + far.socket.getLocalPort();
        container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .eventRouterBufferSize(64).preferVirtualThreads(false).sbbPerVirtualThread(false).build());
        container.start();
        container.registerSbbType(RelaySbb.class, RelaySbb::new);
        container.createIesDispatcher();
        for (Class<? extends SleeEvent> c : java.util.List.<Class<? extends SleeEvent>>of(SipInviteEvent.class,
                SipCancelEvent.class, SipPrackEvent.class, SipUpdateEvent.class, SipAckEvent.class, SipByeEvent.class,
                SipResponseEvent.class)) {
            container.mapEventToSbb(c, "RelaySbb");
        }
        SipRaConfig config = new SipRaConfig();
        config.setHost("127.0.0.1");
        config.setUdpPort(sipPort);
        config.setTcpPort(0);
        config.setSctpPort(0);
        config.setTlsPort(0);
        config.setDnsEnabled(false);
        endpoint = new SipServletRaEndpoint(new SipServletResourceAdaptor());
        endpoint.setConfig(config);
        container.registerRa(endpoint, endpoint);
    }

    @After
    public void tearDown() {
        endpoint.deactivate();
        container.stop();
        ua.close();
        far.close();
    }

    // ── message helpers ──────────────────────────────────────────────

    private String uaRequest(String method, int cseq, String branch, String toTag, String extra, String body) {
        return method + " sip:bob@127.0.0.1:" + sipPort + " SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:" + ua.socket.getLocalPort() + ";branch=z9hG4bK" + branch + "\r\n"
                + "Max-Forwards: 70\r\nFrom: <sip:alice@ims.lab>;tag=ua-tag\r\n"
                + "To: <sip:bob@ims.lab>" + (toTag == null ? "" : ";tag=" + toTag) + "\r\n"
                + "Call-ID: " + callId + "\r\nCSeq: " + cseq + " " + method + "\r\n" + extra + body(body);
    }

    /** A response of either end: Via / From / To / Call-ID / CSeq copied from the request it received. */
    private static String answer(String request, int status, String reason, String toTag, String extra, String body) {
        String to = line(request, "To");
        return "SIP/2.0 " + status + " " + reason + "\r\n" + line(request, "Via") + "\r\n" + line(request, "From") + "\r\n"
                + (to.contains("tag=") ? to : to + ";tag=" + toTag) + "\r\n" + line(request, "Call-ID") + "\r\n"
                + line(request, "CSeq") + "\r\n" + extra + body(body);
    }

    private static String body(String sdp) {
        return (sdp.isEmpty() ? "" : "Content-Type: application/sdp\r\n") + "Content-Length: " + sdp.length() + "\r\n\r\n" + sdp;
    }

    private static String line(String msg, String header) {
        Matcher m = Pattern.compile("(?m)^" + header + ": .*$").matcher(msg.replace("\r", ""));
        assertTrue(header + " missing in:\n" + msg, m.find());
        return m.group();
    }

    /** All values of a header, on one line or several (RFC 3261 §7.3.1). */
    private static List<String> values(String msg, String header) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?m)^" + header + ": (.*)$").matcher(msg.replace("\r", ""));
        while (m.find()) {
            for (String v : m.group(1).split(",")) {
                out.add(v.trim());
            }
        }
        return out;
    }

    private static String tag(String msg, String header) {
        Matcher m = Pattern.compile("tag=([^;\\s]+)").matcher(line(msg, header));
        assertTrue("no tag in " + line(msg, header), m.find());
        return m.group(1);
    }

    private static String branch(String msg) {
        Matcher m = Pattern.compile("branch=([^;\\s]+)").matcher(line(msg, "Via"));
        assertTrue(m.find());
        return m.group(1);
    }

    /** UA calls far, both confirmed. @return {INVITE seen by far, 200 seen by the UA} */
    private String[] establish() throws Exception {
        ua.send(uaRequest("INVITE", 1, "inv", null, ua.contact("alice"), OFFER));
        String invite = far.expect("INVITE ");
        // Header lists, as FreeSWITCH sends them: the 200 was lost because "Allow" has more than one value.
        far.send(answer(invite, 200, "OK", "far-tag", far.contact("bob")
                + "Allow: INVITE, ACK, BYE\r\nSupported: timer, replaces\r\n", ANSWER));
        String ok = ua.expect("SIP/2.0 200");
        assertTrue(ok.endsWith(ANSWER));
        assertEquals("every value is relayed", List.of("INVITE", "ACK", "BYE"), values(ok, "Allow"));
        assertEquals(List.of("timer", "replaces"), values(ok, "Supported"));
        ua.send(uaRequest("ACK", 1, "ack", tag(ok, "To"), "", ""));
        String ack = far.expect("ACK ");
        assertEquals("CSeq: 1 ACK", line(ack, "CSeq"));
        assertEquals("far-tag", tag(ack, "To"));
        return new String[] {invite, ok};
    }

    // ── flows ────────────────────────────────────────────────────────

    /** RFC 3262 §3-§5, RFC 3311 §5, RFC 3261 §9: early media, PRACK, UPDATE, ringing, then the caller gives up. */
    @Test
    public void earlyMediaPrackUpdateThenCancel() throws Exception {
        ua.send(uaRequest("INVITE", 1, "inv", null, ua.contact("alice") + "Supported: 100rel\r\n", OFFER));
        String invite = far.expect("INVITE ");
        assertTrue(invite.endsWith(OFFER));
        assertTrue(line(invite, "Supported").contains("100rel"));

        far.send(answer(invite, 183, "Session Progress", "far-tag",
                far.contact("bob") + "Require: 100rel\r\nRSeq: 77\r\nP-Early-Media: sendrecv\r\n", ANSWER));
        String progress = ua.expect("SIP/2.0 183");
        assertTrue("early media answer reaches the UA", progress.endsWith(ANSWER));
        assertEquals("RSeq: 77", line(progress, "RSeq"));
        assertEquals("Require: 100rel", line(progress, "Require"));
        line(progress, "Contact");
        String toTag = tag(progress, "To");

        // RFC 3262 §4: a retransmission, and a response that skips a number, are discarded.
        far.send(answer(invite, 183, "Session Progress", "far-tag",
                far.contact("bob") + "Require: 100rel\r\nRSeq: 77\r\n", ANSWER));
        far.send(answer(invite, 183, "Session Progress", "far-tag",
                far.contact("bob") + "Require: 100rel\r\nRSeq: 79\r\n", ANSWER));
        ua.expectSilence();

        ua.send(uaRequest("PRACK", 2, "prack", toTag, "RAck: 77 1 INVITE\r\n", ""));
        String prack = far.expect("PRACK ");
        assertEquals("RAck names the far leg's INVITE", "RAck: 77 1 INVITE", line(prack, "RAck"));
        assertEquals("CSeq: 2 PRACK", line(prack, "CSeq"));
        assertFalse("RFC 3262 Table 1: no Contact in PRACK", prack.contains("\nContact:"));
        assertEquals("far-tag", tag(prack, "To"));
        far.send(answer(prack, 200, "OK", "", "", ""));
        assertEquals("the 200 answers the PRACK, not the pending INVITE",
                "CSeq: 2 PRACK", line(ua.expect("SIP/2.0 200"), "CSeq"));

        ua.send(uaRequest("UPDATE", 3, "upd", toTag, ua.contact("alice"), HOLD));
        String update = far.expect("UPDATE ");
        assertTrue(update.endsWith(HOLD));
        far.send(answer(update, 200, "OK", "", far.contact("bob"), ANSWER));
        String updated = ua.expect("SIP/2.0 200");
        assertEquals("CSeq: 3 UPDATE", line(updated, "CSeq"));
        assertTrue(updated.endsWith(ANSWER));

        far.send(answer(invite, 180, "Ringing", "far-tag", far.contact("bob"), ""));
        assertEquals("CSeq: 1 INVITE", line(ua.expect("SIP/2.0 180"), "CSeq"));

        ua.send(uaRequest("CANCEL", 1, "inv", null, "", ""));
        assertEquals("CSeq: 1 CANCEL", line(ua.expect("SIP/2.0 200"), "CSeq"));
        String cancel = far.expect("CANCEL ");
        assertEquals("§9.1: same branch as the INVITE", branch(invite), branch(cancel));
        assertEquals("CSeq: 1 CANCEL", line(cancel, "CSeq"));
        assertEquals("§9.1: same Request-URI", invite.substring(7, invite.indexOf('\r')), cancel.substring(7, cancel.indexOf('\r')));
        assertFalse("§9.1: no Require in CANCEL", cancel.contains("\nRequire:"));
        far.send(answer(cancel, 200, "OK", "far-tag", "", ""));
        far.send(answer(invite, 487, "Request Terminated", "far-tag", "", ""));
        assertEquals("§17.1.1.3: the 487 is ACKed in the INVITE transaction",
                branch(invite), branch(far.expect("ACK ")));
        assertEquals("CSeq: 1 INVITE", line(ua.expect("SIP/2.0 487"), "CSeq"));
        ua.expectSilence();
    }

    /** §9.1: no CANCEL before a provisional response; it goes out as soon as one arrives. */
    @Test
    public void cancelWaitsForAProvisionalResponse() throws Exception {
        ua.send(uaRequest("INVITE", 1, "inv", null, ua.contact("alice"), OFFER));
        String invite = far.expect("INVITE ");
        ua.send(uaRequest("CANCEL", 1, "inv", null, "", ""));
        ua.expect("SIP/2.0 200");
        far.expectSilence();
        far.send(answer(invite, 180, "Ringing", "far-tag", far.contact("bob"), ""));
        assertEquals(branch(invite), branch(far.expect("CANCEL ")));
    }

    /** §9.2: a CANCEL after the final response is answered 200 and changes nothing. */
    @Test
    public void lateCancelHasNoEffect() throws Exception {
        String[] call = establish();
        ua.send(uaRequest("CANCEL", 1, "inv", null, "", ""));
        assertEquals("CSeq: 1 CANCEL", line(ua.expect("SIP/2.0 200"), "CSeq"));
        far.expectSilence();
        ua.send(uaRequest("BYE", 2, "bye", tag(call[1], "To"), "", ""));
        far.expect("BYE ");
    }

    /** §9.2: a CANCEL that matches no transaction. */
    @Test
    public void cancelWithoutInviteGets481() throws Exception {
        ua.send(uaRequest("CANCEL", 1, "none", null, "", ""));
        ua.expect("SIP/2.0 481");
        far.expectSilence();
    }

    /** §15: the called side hangs up. Its BYE must reach the UA, inside the UA's own dialog, and not come back. */
    @Test
    public void byeFromTheFarEndReachesTheUa() throws Exception {
        String[] call = establish();
        far.send("BYE sip:gw@127.0.0.1:" + sipPort + " SIP/2.0\r\nVia: SIP/2.0/UDP 127.0.0.1:" + far.socket.getLocalPort()
                + ";branch=z9hG4bKfarbye\r\nMax-Forwards: 70\r\nFrom: <sip:bob@ims.lab>;tag=far-tag\r\nTo: <sip:alice@ims.lab>;tag="
                + tag(call[0], "From") + "\r\nCall-ID: " + callId + "\r\nCSeq: 1 BYE\r\nContent-Length: 0\r\n\r\n");
        String bye = ua.expect("BYE sip:alice@127.0.0.1:" + ua.socket.getLocalPort());
        assertEquals("From tag = the tag the UA knows us by", tag(call[1], "To"), tag(bye, "From"));
        assertEquals("ua-tag", tag(bye, "To"));
        assertEquals("CSeq: 1 BYE", line(bye, "CSeq"));
        assertFalse("RFC 3261 Table 2: no Contact in BYE", bye.contains("\nContact:"));
        ua.send(answer(bye, 200, "OK", "", "", ""));
        assertEquals("the UA's answer", "CSeq: 1 BYE", line(far.expect("SIP/2.0 200"), "CSeq"));
        far.expectSilence();
    }

    /** §14: a re-INVITE stays in the existing dialog of the other leg, in both directions. */
    @Test
    public void reInviteStaysInTheDialogBothWays() throws Exception {
        String[] call = establish();
        ua.send(uaRequest("INVITE", 2, "hold", tag(call[1], "To"), ua.contact("alice"), HOLD));
        String hold = far.expect("INVITE ");
        assertEquals("same far dialog", "far-tag", tag(hold, "To"));
        assertEquals(tag(call[0], "From"), tag(hold, "From"));
        assertEquals("CSeq: 2 INVITE", line(hold, "CSeq"));
        assertNotEquals(branch(call[0]), branch(hold));
        assertTrue(hold.endsWith(HOLD));
        far.send(answer(hold, 200, "OK", "", far.contact("bob"), ANSWER));
        assertEquals("CSeq: 2 INVITE", line(ua.expect("SIP/2.0 200"), "CSeq"));
        ua.send(uaRequest("ACK", 2, "holdack", tag(call[1], "To"), "", ""));
        assertEquals("CSeq: 2 ACK", line(far.expect("ACK "), "CSeq"));

        String head = " sip:gw@127.0.0.1:" + sipPort + " SIP/2.0\r\nVia: SIP/2.0/UDP 127.0.0.1:" + far.socket.getLocalPort();
        String ids = "\r\nMax-Forwards: 70\r\nFrom: <sip:bob@ims.lab>;tag=far-tag\r\nTo: <sip:alice@ims.lab>;tag="
                + tag(call[0], "From") + "\r\nCall-ID: " + callId + "\r\n";
        far.send("INVITE" + head + ";branch=z9hG4bKfarinv" + ids + "CSeq: 1 INVITE\r\n" + far.contact("bob") + body(HOLD));
        String toUa = ua.expect("INVITE sip:alice@127.0.0.1:" + ua.socket.getLocalPort());
        assertEquals("ua-tag", tag(toUa, "To"));
        assertTrue("the offer is not lost", toUa.endsWith(HOLD));
        ua.send(answer(toUa, 200, "OK", "", ua.contact("alice"), OFFER));
        String ok = far.expect("SIP/2.0 200");
        assertEquals("CSeq: 1 INVITE", line(ok, "CSeq"));
        assertTrue(ok.endsWith(OFFER));
        far.send("ACK" + head + ";branch=z9hG4bKfarack" + ids + "CSeq: 1 ACK\r\nContent-Length: 0\r\n\r\n");
        assertEquals("the ACK goes to the side that sent the 200", "ua-tag", tag(ua.expect("ACK "), "To"));

        ua.send(uaRequest("BYE", 3, "bye", tag(call[1], "To"), "", ""));
        String bye = far.expect("BYE ");
        assertEquals("far-tag", tag(bye, "To"));
        far.send(answer(bye, 200, "OK", "", "", ""));
        assertEquals("CSeq: 3 BYE", line(ua.expect("SIP/2.0 200"), "CSeq"));
    }

    /** §12.2.2: a BYE whose From tag belongs to neither side gets 481 and travels no further. */
    @Test
    public void byeOutsideTheDialogGets481() throws Exception {
        String[] call = establish();
        far.send("BYE sip:gw@127.0.0.1:" + sipPort + " SIP/2.0\r\nVia: SIP/2.0/UDP 127.0.0.1:" + far.socket.getLocalPort()
                + ";branch=z9hG4bKstray\r\nMax-Forwards: 70\r\nFrom: <sip:bob@ims.lab>;tag=other\r\nTo: <sip:alice@ims.lab>;tag="
                + tag(call[0], "From") + "\r\nCall-ID: " + callId + "\r\nCSeq: 9 BYE\r\nContent-Length: 0\r\n\r\n");
        assertEquals("CSeq: 9 BYE", line(far.expect("SIP/2.0 481"), "CSeq"));
        ua.expectSilence();
    }

    /** §14.1: a refused re-INVITE does not end the call. */
    @Test
    public void refusedReInviteKeepsTheCall() throws Exception {
        String[] call = establish();
        ua.send(uaRequest("INVITE", 2, "hold", tag(call[1], "To"), ua.contact("alice"), HOLD));
        String hold = far.expect("INVITE ");
        far.send(answer(hold, 488, "Not Acceptable Here", "", "", ""));
        assertEquals("CSeq: 2 INVITE", line(ua.expect("SIP/2.0 488"), "CSeq"));
        assertEquals(branch(hold), branch(far.expect("ACK ")));
        ua.send(uaRequest("ACK", 2, "hold", tag(call[1], "To"), "", ""));
        ua.send(uaRequest("BYE", 3, "bye", tag(call[1], "To"), "", ""));
        String bye = far.expect("BYE ");
        assertEquals("far-tag", tag(bye, "To"));
        assertFalse(bye.contains("CSeq: 1 "));
    }
}
