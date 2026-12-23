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
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * RFC 3261 §8.2.2.3 (Require at a UAS) / §16.3 item 5 (Proxy-Require at a proxy) over a real UDP
 * socket: an option tag the deployment does not understand is answered 420 with Unsupported and
 * never delivered as an event; an understood tag is delivered.
 */
public class SipRequireRejectionTest {

    private static final class RecordingBootstrapPort implements RaBootstrapPort {
        final List<SleeEvent> firedEvents = new ArrayList<>();

        @Override
        public ActivityHandle createActivityHandle(String id) {
            return () -> id;
        }

        @Override
        public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) {
            firedEvents.add(event);
        }
    }

    private SipServletResourceAdaptor ra;
    private RecordingBootstrapPort bootstrap;
    private DatagramSocket socket;
    private int sipPort;
    private int branch;

    @Before
    public void setUp() throws Exception {
        try (DatagramSocket probe = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            sipPort = probe.getLocalPort();
        }
        ra = new SipServletResourceAdaptor();
        bootstrap = new RecordingBootstrapPort();
        SipRaConfig config = new SipRaConfig();
        config.setHost("127.0.0.1");
        config.setUdpPort(sipPort);
        config.setTcpPort(0);
        config.setSctpPort(0);
        config.setTlsPort(0);
        config.setDnsEnabled(false);
        ra.setConfig(config);
        ra.setBootstrapPort(bootstrap);
        ra.raConfigure();
        ra.raActive();

        socket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        socket.setSoTimeout(5_000);
    }

    @After
    public void tearDown() {
        if (socket != null) {
            socket.close();
        }
        if (ra != null) {
            ra.raUnconfigure();
        }
    }

    @Test
    public void unknownRequireIsAnswered420WithUnsupportedAndNotFired() throws Exception {
        sendRegister("Require: foo, path\r\n");

        String response = receive();
        assertTrue(response, response.startsWith("SIP/2.0 420 Bad Extension"));
        assertTrue(response, response.contains("Unsupported: foo"));
        assertFalse("an understood tag must not be listed as unsupported",
                response.contains("Unsupported: foo, path"));
        assertTrue("a rejected option must not reach the SBB", bootstrap.firedEvents.isEmpty());
    }

    @Test
    public void unknownProxyRequireIsAnswered420() throws Exception {
        sendRegister("Proxy-Require: bar\r\n");

        String response = receive();
        assertTrue(response, response.startsWith("SIP/2.0 420 Bad Extension"));
        assertTrue(response, response.contains("Unsupported: bar"));
    }

    @Test
    public void understoodRequireIsDeliveredAsEvent() throws Exception {
        sendRegister("Require: path\r\n");

        long deadline = System.currentTimeMillis() + 5_000;
        while (bootstrap.firedEvents.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertFalse("REGISTER event not delivered", bootstrap.firedEvents.isEmpty());
        SipRegisterEvent event = (SipRegisterEvent) bootstrap.firedEvents.get(0);
        assertTrue(event.hasRequire("path"));

        // A deployment-specific tag is understood once configured (SipRaConfig).
        ra.config().setUnderstoodOptionTags(java.util.Set.of("foo"));
        sendRegister("Require: foo\r\n");
        deadline = System.currentTimeMillis() + 5_000;
        while (bootstrap.firedEvents.size() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(2, bootstrap.firedEvents.size());
        assertTrue(((SipRegisterEvent) bootstrap.firedEvents.get(1)).hasRequire("foo"));
    }

    @Test
    public void registerWithImsInputsReachesTheSbbEvent() throws Exception {
        sendRegister("Require: path\r\n"
                + "Security-Client: ipsec-3gpp; alg=hmac-md5-96; prot=esp; mod=trans; "
                + "spi-c=23456789; spi-s=12345678; port-c=2266; port-s=4002\r\n"
                + "Authorization: Digest username=\"alice@ims.lab\", realm=\"ims.lab\", nonce=\"n\", "
                + "uri=\"sip:ims.lab\", response=\"r\", integrity-protected=yes\r\n");

        long deadline = System.currentTimeMillis() + 5_000;
        while (bootstrap.firedEvents.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertFalse("REGISTER event not delivered", bootstrap.firedEvents.isEmpty());
        SipRegisterEvent event = (SipRegisterEvent) bootstrap.firedEvents.get(0);
        assertTrue(event.hasRequire("path"));
        assertEquals("yes", event.integrityProtected());
        assertEquals(1, event.securityClient().size());
        assertTrue(event.securityClient().getFirst().startsWith("ipsec-3gpp"));
    }

    private void sendRegister(String extraHeader) throws Exception {
        String raw = "REGISTER sip:ims.lab SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:" + socket.getLocalPort()
                + ";branch=z9hG4bKreq" + branch++ + "\r\n"
                + "Max-Forwards: 70\r\n"
                + "To: <sip:alice@ims.lab>\r\n"
                + "From: <sip:alice@ims.lab>;tag=ue-tag\r\n"
                + "Call-ID: require-" + System.nanoTime() + "@127.0.0.1\r\n"
                + "CSeq: 1 REGISTER\r\n"
                + "Contact: <sip:alice@127.0.0.1:" + socket.getLocalPort() + ">\r\n"
                + "Expires: 600\r\n"
                + extraHeader
                + "Content-Length: 0\r\n\r\n";
        byte[] bytes = raw.getBytes(StandardCharsets.US_ASCII);
        socket.send(new DatagramPacket(bytes, bytes.length,
                new InetSocketAddress("127.0.0.1", sipPort)));
    }

    private String receive() throws Exception {
        byte[] buf = new byte[8192];
        DatagramPacket in = new DatagramPacket(buf, buf.length);
        socket.receive(in);
        return new String(in.getData(), 0, in.getLength(), StandardCharsets.US_ASCII);
    }
}
