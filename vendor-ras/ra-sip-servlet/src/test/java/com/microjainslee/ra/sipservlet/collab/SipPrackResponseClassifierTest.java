/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.ra.sipservlet.events.SipPrackEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** RFC 3262 / RFC 4028 wire extraction: RAck + PRACK SDP, CSeq method, relay headers. */
public class SipPrackResponseClassifierTest {

    private static SIPMessage parse(String raw) throws Exception {
        return new StringMsgParser().parseSIPMessage(
                raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
    }

    @Test
    public void prackExposesRackPartsAndSdp() throws Exception {
        String sdp = "v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\n";
        String raw = "PRACK sip:uas@127.0.0.1:5062 SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bKpr1\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:gw@example.com>;tag=uas-tag\r\n"
                + "From: <sip:alice@example.com>;tag=uac-tag\r\n"
                + "Call-ID: prack-1@127.0.0.1\r\n"
                + "CSeq: 2 PRACK\r\n"
                + "RAck: 7 1 INVITE\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + sdp.length() + "\r\n\r\n" + sdp;

        SipPrackEvent e = (SipPrackEvent) new DefaultSipEventClassifier()
                .classify(parse(raw), "prack-1@127.0.0.1");

        assertEquals("7", e.rackNumber());
        assertEquals("INVITE", e.rackMethod());
        assertTrue("answer SDP must reach the event", e.sdpBody().contains("v=0"));
        assertEquals("7 1 INVITE", e.raAckValue(1L));
    }

    @Test
    public void responseEventCarriesTheCseqMethodSo200PrackIsNot200Invite() throws Exception {
        String base = "SIP/2.0 200 OK\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bKresp\r\n"
                + "To: <sip:gw@example.com>;tag=uas-tag\r\n"
                + "From: <sip:alice@example.com>;tag=uac-tag\r\n"
                + "Call-ID: cseq-method@127.0.0.1\r\n"
                + "%s"
                + "Content-Length: 0\r\n\r\n";

        DefaultSipEventClassifier classifier = new DefaultSipEventClassifier();
        SipResponseEvent prack = (SipResponseEvent) classifier.classify(
                parse(String.format(base, "CSeq: 2 PRACK\r\n")), "cseq-method@127.0.0.1");
        SipResponseEvent invite = (SipResponseEvent) classifier.classify(
                parse(String.format(base, "CSeq: 1 INVITE\r\n")), "cseq-method@127.0.0.1");

        assertEquals("PRACK", prack.cseqMethod());
        assertEquals("INVITE", invite.cseqMethod());
        assertEquals(200, prack.statusCode());
        assertEquals("RESPONSE", prack.method());
        // Legacy constructor keeps INVITE as a compatible default.
        assertEquals("INVITE", new SipResponseEvent("c", 200, "OK", "", "", java.util.List.of())
                .cseqMethod());
    }

    @Test
    public void reliableProvisionalRelaysRseqRequirePHeadersAndSessionTimers() throws Exception {
        String sdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n";
        String raw = "SIP/2.0 183 Session Progress\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bKfar183\r\n"
                + "To: <sip:gw@example.com>;tag=uas-tag\r\n"
                + "From: <sip:alice@example.com>;tag=uac-tag\r\n"
                + "Call-ID: reliable-1@127.0.0.1\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "RSeq: 42\r\n"
                + "Require: 100rel\r\n"
                + "P-Early-Media: sendrecv\r\n"
                + "Session-Expires: 3600;refresher=uas\r\n"
                + "Min-SE: 90\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + sdp.length() + "\r\n\r\n" + sdp;

        SipResponseEvent e = (SipResponseEvent) new DefaultSipEventClassifier()
                .classify(parse(raw), "reliable-1@127.0.0.1");

        assertTrue("must be recognised as reliable provisional", e.isReliableProvisional());
        assertEquals("42", e.extraHeaders().get("RSeq"));
        assertEquals("100rel", e.extraHeaders().get("Require"));
        assertEquals("sendrecv", e.extraHeaders().get("P-Early-Media"));
        assertTrue(e.extraHeaders().get("Session-Expires").contains("refresher=uas"));
        assertEquals("90", e.extraHeaders().get("Min-SE"));
        assertTrue(e.sdpBody().contains("v=0"));
    }
}
