/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.collab;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.ra.sipservlet.SipRaConfig;
import com.microjainslee.ra.sipservlet.command.SendRegister;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import com.microjainslee.ra.sipservlet.transport.SipTransport;

import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import org.junit.Before;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * REGISTER surface for TS 24.229 registration (F3 / F15): the inbound event carries the
 * Require / Security-Client / Security-Verify / integrity-protected / P-Visited-Network-ID
 * inputs and the RFC 3261 §10.3 step 7 expiration resolution; the outbound path carries what
 * the P-CSCF SBB sets and rewrites.
 */
public class SipRegisterSurfaceTest {

    private static final String CALL_ID = "reg-surface@192.0.2.10";
    private static final InetSocketAddress PEER = new InetSocketAddress("127.0.0.1", 45070);

    private static final String SEC_CLIENT =
            "ipsec-3gpp; alg=hmac-md5-96; prot=esp; mod=trans; spi-c=23456789; spi-s=12345678; port-c=2266; port-s=4002; q=0.1";
    private static final String SEC_VERIFY =
            "ipsec-3gpp; alg=hmac-md5-96; prot=esp; mod=trans; spi-c=12345678; spi-s=23456789; port-c=4002; port-s=2266; q=0.1";

    private static final String REGISTER =
            "REGISTER sip:ims.lab SIP/2.0\r\n"
            + "Via: SIP/2.0/UDP 192.0.2.10:5060;branch=z9hG4bKreg-surface\r\n"
            + "Max-Forwards: 70\r\n"
            + "To: <sip:alice@ims.lab>\r\n"
            + "From: <sip:alice@ims.lab>;tag=ue-tag\r\n"
            + "Call-ID: " + CALL_ID + "\r\n"
            + "CSeq: 1 REGISTER\r\n"
            + "Contact: <sip:alice@192.0.2.10:5060>;expires=600\r\n"
            + "Expires: 3600\r\n"
            + "Require: path, sec-agree\r\n"
            + "Proxy-Require: sec-agree\r\n"
            + "Security-Client: " + SEC_CLIENT + "\r\n"
            + "Security-Verify: " + SEC_VERIFY + "\r\n"
            + "Authorization: Digest username=\"alice@ims.lab\", realm=\"ims.lab\", nonce=\"abc\", "
            + "uri=\"sip:ims.lab\", response=\"r\", integrity-protected=yes\r\n"
            + "P-Visited-Network-ID: visited.example.net\r\n"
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

    private static SipRegisterEvent classify(String raw) throws Exception {
        return (SipRegisterEvent) new DefaultSipEventClassifier().classify(parse(raw), CALL_ID);
    }

    private void record(String raw) throws Exception {
        registry.recordInbound(CALL_ID, () -> CALL_ID, parse(raw), PEER, "UDP");
    }

    // ── inbound surface (F3 / F15 inputs) ─────────────────────────

    @Test
    public void registerEventCarriesRequireSecurityAndIntegrityInputs() throws Exception {
        SipRegisterEvent e = classify(REGISTER);

        assertEquals(List.of("path", "sec-agree"), e.requireOptionTags());
        assertEquals(List.of("sec-agree"), e.proxyRequireOptionTags());
        assertEquals(1, e.securityClient().size());
        assertTrue(e.securityClient().getFirst().startsWith("ipsec-3gpp"));
        assertTrue(e.securityClient().getFirst().contains("alg=hmac-md5-96"));
        assertTrue(e.securityClient().getFirst().contains("port-s=4002"));
        assertEquals(1, e.securityVerify().size());
        assertTrue(e.securityVerify().getFirst().startsWith("ipsec-3gpp"));
        assertEquals("the UE value is delivered as received",
                "yes", e.integrityProtected());
        assertEquals("visited.example.net", e.pVisitedNetworkId());
        assertTrue(e.hasRequire("path"));
        assertTrue(e.hasProxyRequire("sec-agree"));
        assertTrue(e.hasIntegrityProtected());
    }

    /** RFC 3261 §10.3 step 7: Contact expires parameter first, then Expires. */
    @Test
    public void contactExpiresWinsOverExpiresHeader() throws Exception {
        SipRegisterEvent e = classify(REGISTER);

        assertEquals(600, e.expires());
        assertEquals(SipRegisterEvent.EXPIRES_FROM_CONTACT, e.expiresSource());
        assertEquals(Integer.valueOf(600), e.contactExpires());
        assertEquals(Integer.valueOf(3600), e.expiresHeader());
    }

    @Test
    public void expiresHeaderUsedWhenContactHasNoExpiresParameter() throws Exception {
        SipRegisterEvent e = classify(REGISTER.replace(";expires=600", ""));

        assertEquals(3600, e.expires());
        assertEquals(SipRegisterEvent.EXPIRES_FROM_HEADER, e.expiresSource());
        assertNull(e.contactExpires());
        assertEquals(Integer.valueOf(3600), e.expiresHeader());
    }

    @Test
    public void localDefaultUsedWhenNeitherExpirationIsPresent() throws Exception {
        SipRegisterEvent e = classify(REGISTER.replace(";expires=600", "")
                .replace("Expires: 3600\r\n", ""));

        assertEquals(3600, e.expires());
        assertEquals(SipRegisterEvent.EXPIRES_FROM_DEFAULT, e.expiresSource());
        assertNull(e.contactExpires());
        assertNull(e.expiresHeader());
    }

    @Test
    public void contactExpiresZeroIsNotMistakenForAbsent() throws Exception {
        SipRegisterEvent e = classify(REGISTER.replace(";expires=600", ";expires=0"));

        assertEquals(0, e.expires());
        assertEquals(SipRegisterEvent.EXPIRES_FROM_CONTACT, e.expiresSource());
    }

    /** RFC 3261 §10.2.2: {@code Contact: *} is a wildcard, not a URI the event may crash on. */
    @Test
    public void wildcardDeregistrationContactIsExposed() throws Exception {
        String wildcard = "REGISTER sip:ims.lab SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 192.0.2.10:5060;branch=z9hG4bKwild\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:alice@ims.lab>\r\n"
                + "From: <sip:alice@ims.lab>;tag=ue-tag\r\n"
                + "Call-ID: wildcard@192.0.2.10\r\n"
                + "CSeq: 2 REGISTER\r\n"
                + "Contact: *\r\n"
                + "Expires: 0\r\n"
                + "Content-Length: 0\r\n\r\n";

        SipRegisterEvent e = classify(wildcard);
        assertEquals("*", e.contactUri());
        assertEquals(0, e.expires());
        assertEquals(SipRegisterEvent.EXPIRES_FROM_HEADER, e.expiresSource());
    }

    // ── outbound surface (SBB sets / rewrites) ────────────────────

    @Test
    public void outboundRegisterCarriesSbbRequireChargingVectorVisitedNetworkAndPath() {
        Map<String, List<String>> ext = new LinkedHashMap<>();
        ext.put("Require", List.of("path"));
        ext.put("Path", List.of("<sip:flowtoken@127.0.0.1:5060;lr;ob>"));
        ext.put("P-Charging-Vector", List.of("icid-value=\"w34\"@ims.lab;orig-ioi=ims.lab"));
        ext.put("P-Visited-Network-ID", List.of("visited.example.net"));
        sender.send(new SendRegister("reg-out-1", "sip:icscf@127.0.0.1:5063",
                "sip:pcscf@ims.lab", "sip:alice@ims.lab", "sip:pcscf@127.0.0.1:5060", 3600, ext));

        String wire = transport.sent.get(0);
        assertTrue(firstLine(wire), wire.startsWith("REGISTER sip:icscf@127.0.0.1:5063 SIP/2.0"));
        assertTrue(wire.contains("Require: path"));
        assertTrue(wire.contains("Path: <sip:flowtoken@127.0.0.1:5060;lr;ob>"));
        assertTrue(wire, wire.contains("P-Charging-Vector: icid-value=\"w34\"@ims.lab;orig-ioi=ims.lab"));
        assertTrue(wire.contains("P-Visited-Network-ID: visited.example.net"));
        assertEquals(5063, transport.targets.get(0).getPort());
    }

    /** TS 24.229 §5.2.2.1 step 4B: the UE's integrity-protected is removed / replaced by the P-CSCF's. */
    @Test
    public void outboundRegisterRewritesIntegrityProtected() {
        Map<String, List<String>> ext = Map.of("Authorization", List.of(
                "Digest username=\"alice@ims.lab\", realm=\"ims.lab\", nonce=\"abc\", "
                + "uri=\"sip:icscf@ims.lab\", response=\"r\", integrity-protected=yes"));

        sender.send(new SendRegister("reg-out-2", "sip:icscf@127.0.0.1:5063",
                "sip:pcscf@ims.lab", "sip:alice@ims.lab", "sip:pcscf@127.0.0.1:5060", 3600, ext, "no"));
        String replaced = transport.sent.get(0);
        assertTrue(replaced, replaced.contains("integrity-protected=no"));
        assertFalse("the UE value must not survive", replaced.contains("integrity-protected=yes"));

        sender.send(new SendRegister("reg-out-3", "sip:icscf@127.0.0.1:5063",
                "sip:pcscf@ims.lab", "sip:alice@ims.lab", "sip:pcscf@127.0.0.1:5060", 3600, ext, ""));
        String removed = transport.sent.get(1);
        assertFalse("empty rewrite removes the parameter", removed.contains("integrity-protected"));
    }

    @Test
    public void unauthorizedChallengeCarriesSecurityServer() throws Exception {
        record(REGISTER);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Security-Server", "ipsec-3gpp; alg=hmac-md5-96; prot=esp; mod=trans; "
                + "spi-c=12345678; spi-s=23456789; port-c=4002; port-s=2266; q=0.1");
        headers.put("WWW-Authenticate", "Digest realm=\"ims.lab\", nonce=\"abc\", algorithm=MD5, qop=\"auth\"");

        sender.send(new SendResponse(CALL_ID, 401, "Unauthorized", headers, ""));

        String wire = transport.sent.get(0);
        assertTrue(firstLine(wire), wire.startsWith("SIP/2.0 401 Unauthorized"));
        assertTrue(wire, wire.contains("Security-Server: ipsec-3gpp"));
        assertTrue(wire, wire.contains("port-s=2266"));
        assertTrue(wire, wire.contains("WWW-Authenticate:"));
        assertTrue("401 must carry a To tag (RFC 3261 §8.2.6.2)",
                wire.matches("(?s).*To:[^\\r\\n]*tag=.*"));
    }

    /** TS 24.229 §5.4.1.7: third-party REGISTER to the AS with the S-CSCF Contact and Expires: 0. */
    @Test
    public void thirdPartyRegisterWithExpiresZeroTargetsTheAs() {
        sender.send(new SendRegister("third-party-1", "sip:as@127.0.0.1:5070",
                "sip:scscf@ims.lab", "sip:alice@ims.lab", "sip:scscf@127.0.0.1:5061", 0));

        String wire = transport.sent.get(0);
        assertTrue(firstLine(wire), wire.startsWith("REGISTER sip:as@127.0.0.1:5070 SIP/2.0"));
        assertTrue("Contact is the S-CSCF's, not the UE's", wire.contains("Contact: <sip:scscf@127.0.0.1:5061>"));
        assertTrue(wire.contains("Expires: 0"));
        assertEquals(5070, transport.targets.get(0).getPort());
    }

    private static String firstLine(String wire) {
        int idx = wire.indexOf('\r');
        return idx < 0 ? wire : wire.substring(0, idx);
    }
}
