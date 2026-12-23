/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.ra.sipservlet.SipRaConfig;
import com.microjainslee.ra.sipservlet.command.SendNotify;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SendSubscribe;
import com.microjainslee.ra.sipservlet.events.SipNotifyEvent;
import com.microjainslee.ra.sipservlet.events.SipSubscribeEvent;
import com.microjainslee.ra.sipservlet.transport.SipTransport;

import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import org.junit.Before;
import org.junit.Test;

import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * SUBSCRIBE / NOTIFY surface for the {@code reg} event package (F6 / F13 companion): the inbound
 * events carry the dialog identifiers a NOTIFY must be correlated to, and SendNotify /
 * SendSubscribe emit on that dialog (RFC 6665 §3.1, §4.1.2.2, §4.2.2).
 */
public class SipSubscriptionSurfaceTest {

    private static final String SUB_CALL_ID = "sub-surface@192.0.2.10";
    private static final String NOTIFY_CALL_ID = "sub-refresh@192.0.2.10";
    private static final InetSocketAddress PEER = new InetSocketAddress("127.0.0.1", 45071);

    private static final String REGINFO = "<reginfo xmlns=\"urn:ietf:params:xml:ns:reginfo\" version=\"0\" state=\"full\">"
            + "<registration aor=\"sip:alice@ims.lab\" id=\"1\" state=\"active\">"
            + "<contact id=\"c1\" state=\"active\" event=\"registered\">"
            + "<uri>sip:alice@192.0.2.10:5060</uri></contact></registration></reginfo>";

    private static final String SUBSCRIBE =
            "SUBSCRIBE sip:scscf.ims.lab SIP/2.0\r\n"
            + "Via: SIP/2.0/UDP 192.0.2.10:5060;branch=z9hG4bKsub-surface\r\n"
            + "Max-Forwards: 70\r\n"
            + "To: <sip:alice@ims.lab>\r\n"
            + "From: <sip:alice@ims.lab>;tag=ue-tag\r\n"
            + "Call-ID: " + SUB_CALL_ID + "\r\n"
            + "CSeq: 1 SUBSCRIBE\r\n"
            + "Contact: <sip:alice@192.0.2.10:5060>\r\n"
            + "Event: reg\r\n"
            + "Expires: 600\r\n"
            + "Accept: application/reginfo+xml\r\n"
            + "Content-Type: application/simple-filter+xml\r\n"
            + "Content-Length: 12\r\n\r\n"
            + "<filter-set/>";

    private static final String NOTIFY =
            "NOTIFY sip:as@192.0.2.20:5060 SIP/2.0\r\n"
            + "Via: SIP/2.0/UDP 192.0.2.30:5060;branch=z9hG4bKnotify\r\n"
            + "Max-Forwards: 70\r\n"
            + "To: <sip:as@ims.lab>;tag=as-tag\r\n"
            + "From: <sip:scscf@ims.lab>;tag=scscf-tag\r\n"
            + "Call-ID: " + NOTIFY_CALL_ID + "\r\n"
            + "CSeq: 7 NOTIFY\r\n"
            + "Contact: <sip:scscf@127.0.0.1:5061>\r\n"
            + "Event: reg\r\n"
            + "Subscription-State: active;expires=300\r\n"
            + "Content-Type: application/reginfo+xml\r\n"
            + "Content-Length: " + REGINFO.length() + "\r\n\r\n"
            + REGINFO;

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
    public void setUp() {
        registry = new DialogRegistry();
        transport = new CapturingTransport();
        Map<String, SipTransport> transports = new HashMap<>();
        transports.put("UDP", transport);
        SipRaConfig config = new SipRaConfig();
        config.setHost("127.0.0.1");
        config.setUdpPort(5060);
        sender = new NettySipOutboundSender(config, registry, transports);
    }

    private static SIPMessage parse(String raw) throws Exception {
        return new StringMsgParser().parseSIPMessage(
                raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
    }

    private void record(String callId, String raw) throws Exception {
        registry.recordInbound(callId, () -> callId, parse(raw), PEER, "UDP");
    }

    // ── inbound surface ───────────────────────────────────────────

    @Test
    public void subscribeEventCarriesDialogTagsAndFilterBody() throws Exception {
        SipSubscribeEvent e = (SipSubscribeEvent) new DefaultSipEventClassifier()
                .classify(parse(SUBSCRIBE), SUB_CALL_ID);

        assertEquals("reg", e.eventType());
        assertEquals(600, e.expires());
        assertEquals("ue-tag", e.fromTag());
        assertNull("the first SUBSCRIBE has no notifier tag yet", e.toTag());
        assertEquals("<filter-set/>", e.body());
        assertEquals("application/simple-filter+xml", e.contentType());
        assertEquals(List.of("application/reginfo+xml"), e.acceptHeaders());
    }

    @Test
    public void notifyEventCarriesTagsAndSubscriptionStateWithoutHeaderName() throws Exception {
        SipNotifyEvent e = (SipNotifyEvent) new DefaultSipEventClassifier()
                .classify(parse(NOTIFY), NOTIFY_CALL_ID);

        assertEquals("reg", e.eventType());
        assertEquals("active;expires=300", e.subscriptionState());
        assertEquals("scscf-tag", e.fromTag());
        assertEquals("as-tag", e.toTag());
        assertEquals("application/reginfo+xml", e.contentType());
        assertTrue(e.body().contains("reginfo"));
    }

    // ── outbound surface ─────────────────────────────────────────

    /** RFC 6665 §4.2.1.2: the NOTIFY follows the 200 to the SUBSCRIBE, in the same dialog. */
    @Test
    public void notifyIsEmittedOnTheSubscriptionDialog() throws Exception {
        record(SUB_CALL_ID, SUBSCRIBE);

        assertTrue(sender.send(new SendResponse(SUB_CALL_ID, 200, "OK",
                Map.of("Expires", "600"), "")));
        assertTrue(sender.send(new SendNotify(SUB_CALL_ID, "reg", "active;expires=600",
                "application/reginfo+xml", REGINFO)));

        String ok = transport.sent.get(0);
        String notify = transport.sent.get(1);
        assertTrue(ok, ok.contains("Expires: 600"));
        assertTrue(firstLine(notify), notify.startsWith("NOTIFY sip:alice@192.0.2.10:5060 SIP/2.0"));
        assertTrue(notify.contains("Call-ID: " + SUB_CALL_ID));
        assertTrue(notify.contains("Event: reg"));
        assertTrue(notify.contains("Subscription-State: active;expires=600"));
        assertTrue(notify.contains("Content-Type: application/reginfo+xml"));
        assertTrue(notify.contains(REGINFO));
        assertTrue(notify.contains("CSeq: 1 NOTIFY"));

        String toTag200 = ((ToHeader) parse(ok).getHeader(ToHeader.NAME)).getTag();
        String fromTagNotify = ((FromHeader) parse(notify).getHeader(FromHeader.NAME)).getTag();
        assertEquals("the NOTIFY belongs to the dialog the 200 created", toTag200, fromTagNotify);
        assertEquals("ue-tag", ((ToHeader) parse(notify).getHeader(ToHeader.NAME)).getTag());
        assertEquals(PEER, transport.targets.get(1));
    }

    /** RFC 6665 §4.1.2.2 / §4.1.2.3: refresh (Expires > 0) and unsubscribe (Expires: 0) on the NOTIFY dialog. */
    @Test
    public void subscribeRefreshAndTerminateUseTheSubscriptionDialog() throws Exception {
        record(NOTIFY_CALL_ID, NOTIFY);

        assertTrue(sender.send(new SendSubscribe(NOTIFY_CALL_ID, "reg", 300,
                List.of("application/reginfo+xml"))));
        String refresh = transport.sent.get(0);
        assertTrue(firstLine(refresh), refresh.startsWith("SUBSCRIBE sip:scscf@127.0.0.1:5061 SIP/2.0"));
        assertTrue(refresh.contains("From: <sip:as@ims.lab>;tag=as-tag"));
        assertTrue(refresh.contains("To: <sip:scscf@ims.lab>;tag=scscf-tag"));
        assertTrue(refresh.contains("Event: reg"));
        assertTrue(refresh.contains("Expires: 300"));
        assertTrue(refresh.contains("Accept: application/reginfo+xml"));
        assertTrue(refresh.contains("CSeq: 1 SUBSCRIBE"));

        assertTrue(sender.send(new SendSubscribe(NOTIFY_CALL_ID, "reg", 0)));
        String terminate = transport.sent.get(1);
        assertTrue(terminate.contains("Expires: 0"));
        assertTrue(terminate.contains("CSeq: 2 SUBSCRIBE"));
    }

    @Test
    public void notifyWithoutSubscriptionDialogIsRejectedNotSent() {
        assertFalse(sender.send(new SendNotify("no-such-call", "reg", "active;expires=60")));
        assertEquals(0, transport.sent.size());
    }

    private static String firstLine(String wire) {
        int idx = wire.indexOf('\r');
        return idx < 0 ? wire : wire.substring(0, idx);
    }
}
