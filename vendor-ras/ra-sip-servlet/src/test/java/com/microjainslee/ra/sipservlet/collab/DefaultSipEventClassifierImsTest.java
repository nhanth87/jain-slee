/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.ims.ImsSipHeaderNames;
import gov.nist.javax.sip.parser.StringMsgParser;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class DefaultSipEventClassifierImsTest {

    @Test
    public void inviteExtractsWhitelistedImsHeaders() throws Exception {
        String raw = """
                INVITE sip:gw@127.0.0.1:5060 SIP/2.0\r
                Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bKims1\r
                Max-Forwards: 70\r
                To: <sip:gw@example.com>\r
                From: <sip:alice@example.com>;tag=t1\r
                Call-ID: ims-classify-1@10.0.0.9\r
                CSeq: 1 INVITE\r
                Contact: <sip:alice@10.0.0.9:5060>\r
                P-Asserted-Identity: <sip:alice@ims.example>\r
                P-Access-Network-Info: 3GPP-E-UTRAN;utran-cell-id-3gpp=001\r
                P-Charging-Vector: icid-value=xyz\r
                X-Ignored: nope\r
                Content-Length: 0\r
                \r
                """;
        var msg = new StringMsgParser().parseSIPMessage(raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
        SipInviteEvent e = (SipInviteEvent) new DefaultSipEventClassifier().classify(msg, "ims-classify-1@10.0.0.9");

        assertEquals("<sip:alice@ims.example>", e.pAssertedIdentity());
        assertTrue(e.imsHeaders().containsKey(ImsSipHeaderNames.P_ACCESS_NETWORK_INFO));
        assertEquals("icid-value=xyz", e.pChargingVector());
        assertTrue(e.fromUri().startsWith("sip:"));
        assertTrue("fromUri must not be a full From header", !e.fromUri().contains("From:"));
        assertTrue("non-whitelist must not appear", !e.imsHeaders().containsKey("X-Ignored"));
    }

    @Test
    public void inviteExtractsRouteValuesWithoutTheHeaderName() throws Exception {
        String raw = """
                INVITE sip:bob@ims.lab SIP/2.0\r
                Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bKims2\r
                Max-Forwards: 70\r
                To: <sip:bob@ims.lab>\r
                From: <sip:alice@ims.lab>;tag=t1\r
                Call-ID: route-classify-1@10.0.0.9\r
                CSeq: 1 INVITE\r
                Contact: <sip:alice@10.0.0.9:5060>\r
                Route: <sip:as@ims.lab;lr>, <sip:token@scscf.ims.lab;lr>\r
                Record-Route: <sip:scscf.ims.lab;lr>\r
                Content-Length: 0\r
                \r
                """;
        var msg = new StringMsgParser().parseSIPMessage(raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
        SipInviteEvent e = (SipInviteEvent) new DefaultSipEventClassifier().classify(msg, "route-classify-1@10.0.0.9");

        // Values are copied back into outbound Route headers by the SBBs; a "Route:" name
        // prefix makes the outbound parse fail and the header is dropped on the wire.
        assertEquals(java.util.List.of("<sip:as@ims.lab;lr>", "<sip:token@scscf.ims.lab;lr>"), e.route());
        assertEquals(java.util.List.of("<sip:scscf.ims.lab;lr>"), e.recordRoute());
    }

    @Test
    public void register401ExtractsWwwAuthenticateForRelay() throws Exception {
        String raw = """
                SIP/2.0 401 Unauthorized\r
                Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bKreg1\r
                From: <sip:alice@ims.lab>;tag=t1\r
                To: <sip:alice@ims.lab>;tag=s1\r
                Call-ID: digest-401@10.0.0.9\r
                CSeq: 1 REGISTER\r
                WWW-Authenticate: Digest realm="ims.lab", nonce="abc", algorithm=MD5, qop="auth"\r
                Content-Length: 0\r
                \r
                """;
        var msg = new StringMsgParser().parseSIPMessage(raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
        var e = (com.microjainslee.ra.sipservlet.events.SipResponseEvent)
                new DefaultSipEventClassifier().classify(msg, "digest-401@10.0.0.9");
        assertEquals(401, e.statusCode());
        assertTrue(e.extraHeaders().get("WWW-Authenticate").contains("algorithm=MD5"));
        assertTrue(e.extraHeaders().get("WWW-Authenticate").contains("ims.lab"));
    }

    @Test
    public void registerStampsReceivedPeerSeparateFromContact() throws Exception {
        String raw = """
                REGISTER sip:ims.lab SIP/2.0\r
                Via: SIP/2.0/UDP 172.21.0.1:5060;branch=z9hG4bKreg-nat\r
                Max-Forwards: 70\r
                To: <sip:alice@ims.lab>\r
                From: <sip:alice@ims.lab>;tag=t1\r
                Call-ID: nat-reg@172.21.0.1\r
                CSeq: 1 REGISTER\r
                Contact: <sip:alice@172.21.0.1:5060>\r
                Expires: 3600\r
                Content-Length: 0\r
                \r
                """;
        var msg = new StringMsgParser().parseSIPMessage(raw.getBytes(StandardCharsets.US_ASCII), true, false, null);
        var peer = new java.net.InetSocketAddress("192.0.2.80", 5060);
        var e = (com.microjainslee.ra.sipservlet.events.SipRegisterEvent)
                new DefaultSipEventClassifier().classify(msg, "nat-reg@172.21.0.1", peer, "UDP");
        assertEquals("sip:alice@172.21.0.1:5060", e.contactUri());
        assertEquals("192.0.2.80", e.receivedHost());
        assertEquals(Integer.valueOf(5060), e.receivedPort());
        assertEquals("UDP", e.receivedTransport());
    }
}
