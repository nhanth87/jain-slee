package com.microjainslee.ra.diameter.transport;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.diameter.DiameterRaConfig;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Cx UAR → UAA across two real Corsac stacks: the answer's AVPs reach the requesting SBB. */
public class CorsacRequestAnswerTest {

    private static final long CX = DiameterRaConfig.APP_CX;
    private static final long VENDOR_3GPP = 10_415L;

    @Test
    public void uarReachesTheHssAndTheUaaComesBackReadable() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Events hssEvents = new Events();
        Events cscfEvents = new Events();

        DiameterRaConfig hssCfg = config("hss.ra.test", port);
        hssCfg.setPeers(List.of(new DiameterRaConfig.Peer("127.0.0.1", 0, "server", "icscf.ra.test", "ra.test", Set.of(CX))));
        DiameterRaConfig cscfCfg = config("icscf.ra.test", 0);
        cscfCfg.setPeers(List.of(new DiameterRaConfig.Peer("127.0.0.1", port, "client", "hss.ra.test", "ra.test", Set.of(CX))));

        CorsacDiameterTransport hss = new CorsacDiameterTransport(hssCfg, new Callbacks());
        CorsacDiameterTransport cscf = new CorsacDiameterTransport(cscfCfg, new Callbacks());
        hss.setBootstrap(hssEvents);
        cscf.setBootstrap(cscfEvents);
        try {
            hss.start();
            cscf.start();
            long deadline = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < deadline && !(cscf.linkUp() && hss.linkUp())) {
                Thread.sleep(100);
            }
            assertTrue("link OPEN both sides", cscf.linkUp() && hss.linkUp());

            cscf.send(new SendDiameterRequest("cx-it-1", CX, 300, "hss.ra.test", "ra.test",
                    Map.of(1, "alice@ra.test")));
            DiameterRequestEvent uar = (DiameterRequestEvent) hssEvents.take();
            assertNotNull("UAR delivered to the HSS SLEE", uar);
            assertEquals(300, uar.commandCode());
            assertEquals("alice@ra.test", uar.avps().get(1));

            hss.send(new SendDiameterAnswer("cx-it-1", CX, 300, 0L, uar.hopByHopId(), uar.endToEndId(),
                    Map.of(), List.of(
                            DiameterAvp.grouped(297, 0L, true, List.of(
                                    DiameterAvp.u32(266, 0L, VENDOR_3GPP, true),
                                    DiameterAvp.u32(298, 0L, 2001L, true))),
                            DiameterAvp.utf8(602, VENDOR_3GPP, "sip:scscf.ra.test:5060", true))));
            DiameterAnswerEvent uaa = (DiameterAnswerEvent) cscfEvents.take();
            assertNotNull("UAA delivered to the I-CSCF SLEE", uaa);
            assertEquals(2001L, uaa.resultCode());
            assertNull("first-registration Experimental-Result has no base Result-Code", uaa.avps().get(268));
            assertEquals("Server-Name readable from the answer", "sip:scscf.ra.test:5060", uaa.avps().get(602));
            assertExperimentalResult(uaa, 2001L);

            // TS 29.229 shape: SUBSEQUENT_REGISTRATION as Experimental-Result only, no Result-Code
            // (Corsac used to NPE on such an answer and drop it).
            cscf.send(new SendDiameterRequest("cx-it-2", CX, 300, "hss.ra.test", "ra.test",
                    Map.of(1, "alice@ra.test")));
            DiameterRequestEvent uar2 = (DiameterRequestEvent) hssEvents.take();
            hss.send(new SendDiameterAnswer("cx-it-2", CX, 300, 0L, uar2.hopByHopId(), uar2.endToEndId(),
                    Map.of(), List.of(
                            DiameterAvp.grouped(297, 0L, true, List.of(
                                    DiameterAvp.u32(266, 0L, VENDOR_3GPP, true),
                                    DiameterAvp.u32(298, 0L, 2002L, true))),
                            DiameterAvp.utf8(602, VENDOR_3GPP, "sip:scscf.ra.test:5060", true))));
            DiameterAnswerEvent uaa2 = (DiameterAnswerEvent) cscfEvents.take();
            assertNotNull("Experimental-Result-only UAA delivered", uaa2);
            assertEquals("outcome = Experimental-Result-Code", 2002L, uaa2.resultCode());
            assertEquals("2002", uaa2.avps().get(298));
            assertNull("no Result-Code AVP on the wire", uaa2.avps().get(268));
            assertExperimentalResult(uaa2, 2002L);

            cscf.send(new SendDiameterRequest("cx-it-3", CX, 303, "hss.ra.test", "ra.test",
                    Map.of(1, "alice@ra.test")));
            DiameterRequestEvent sar = (DiameterRequestEvent) hssEvents.take();
            assertNotNull("SAR delivered", sar);
            hss.send(new SendDiameterAnswer("cx-it-3", CX, 303, 5012L,
                    sar.hopByHopId(), sar.endToEndId(), Map.of()));
            DiameterAnswerEvent saa = (DiameterAnswerEvent) cscfEvents.take();
            assertNotNull("5012 SAA delivered", saa);
            assertEquals("TS 29.228 exception remains a base result", 5012L, saa.resultCode());
            assertEquals("base Result-Code available", "5012", saa.avps().get(268));
            assertNull("5012 is not Experimental-Result-Code", saa.avps().get(298));
            assertNull("no Experimental-Result group for base 5012", saa.avps().get(297));
        } finally {
            cscf.stop();
            hss.stop();
        }
    }

    /**
     * Each Corsac inbound message waits on a worker's local queue until that worker's blocking poll of the
     * shared queue returns: with the mobius default (100 ms) a request/answer round trip on loopback took
     * ≈ 100 ms (≈ 50 ms per direction — seen as Gx CCR→CCA ≈ 52 ms in the PCRF on the EPC wire).
     */
    @Test
    public void requestAnswerRoundTripIsNotHeldByTheWorkerPoll() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Events hssEvents = new Events();
        Events cscfEvents = new Events();
        DiameterRaConfig hssCfg = config("hss.rtt.test", port);
        hssCfg.setPeers(List.of(new DiameterRaConfig.Peer("127.0.0.1", 0, "server", "icscf.rtt.test", "ra.test", Set.of(CX))));
        DiameterRaConfig cscfCfg = config("icscf.rtt.test", 0);
        cscfCfg.setPeers(List.of(new DiameterRaConfig.Peer("127.0.0.1", port, "client", "hss.rtt.test", "ra.test", Set.of(CX))));
        CorsacDiameterTransport hss = new CorsacDiameterTransport(hssCfg, new Callbacks());
        CorsacDiameterTransport cscf = new CorsacDiameterTransport(cscfCfg, new Callbacks());
        hss.setBootstrap(hssEvents);
        cscf.setBootstrap(cscfEvents);
        try {
            hss.start();
            cscf.start();
            long deadline = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < deadline && !(cscf.linkUp() && hss.linkUp())) {
                Thread.sleep(100);
            }
            assertTrue("link OPEN both sides", cscf.linkUp() && hss.linkUp());
            long[] rtt = new long[30];
            for (int i = 0; i < rtt.length; i++) {
                long t0 = System.nanoTime();
                cscf.send(new SendDiameterRequest("rtt-" + i, CX, 300, "hss.rtt.test", "ra.test",
                        Map.of(1, "alice@ra.test")));
                DiameterRequestEvent uar = (DiameterRequestEvent) hssEvents.take();
                hss.send(SendDiameterAnswer.ok("rtt-" + i, CX, 300,
                        uar.hopByHopId(), uar.endToEndId(), List.of()));
                assertNotNull((DiameterAnswerEvent) cscfEvents.take());
                rtt[i] = (System.nanoTime() - t0) / 1_000_000L;
            }
            long[] warm = java.util.Arrays.copyOfRange(rtt, 10, rtt.length);
            java.util.Arrays.sort(warm);
            long p50 = warm[warm.length / 2];
            assertTrue("loopback request/answer p50 " + p50 + " ms (worker poll would make it ~100)", p50 < 20);
        } finally {
            cscf.stop();
            hss.stop();
        }
    }

    /** RFC 6733 §6.2.1, text lines 4497-4501: unmatched, duplicate, late answers are ignored. */
    @Test
    public void answerWithoutMatchingPeerTransactionIsNotDeliveredToTheSlee() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        Events hssEvents = new Events();
        Events cscfEvents = new Events();
        DiameterRaConfig hssCfg = config("hss.correlation.test", port);
        hssCfg.setPeers(List.of(new DiameterRaConfig.Peer("127.0.0.1", 0, "server",
                "icscf.correlation.test", "ra.test", Set.of(CX))));
        DiameterRaConfig cscfCfg = config("icscf.correlation.test", 0);
        cscfCfg.setRequestTimeoutMs(500L);
        cscfCfg.setPeers(List.of(new DiameterRaConfig.Peer("127.0.0.1", port, "client",
                "hss.correlation.test", "ra.test", Set.of(CX))));

        CorsacDiameterTransport hss = new CorsacDiameterTransport(hssCfg, new Callbacks());
        CorsacDiameterTransport cscf = new CorsacDiameterTransport(cscfCfg, new Callbacks());
        hss.setBootstrap(hssEvents);
        cscf.setBootstrap(cscfEvents);
        List<String> warningMessages = new CopyOnWriteArrayList<>();
        AbstractAppender warningCapture = new AbstractAppender("unmatched-answer-capture", null, null) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(Level.WARN)) {
                    warningMessages.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Logger logger = (Logger) LogManager.getLogger(CorsacDiameterTransport.class);
        warningCapture.start();
        logger.addAppender(warningCapture);
        try {
            hss.start();
            cscf.start();
            long deadline = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < deadline && !(cscf.linkUp() && hss.linkUp())) {
                Thread.sleep(100);
            }
            assertTrue("link OPEN both sides", cscf.linkUp() && hss.linkUp());

            hss.send(answer("unknown-session", 0xffff_fff0L, 0xffff_fff1L));
            assertNull("unknown Hop-by-Hop/peer transaction is discarded",
                    cscfEvents.poll(200, TimeUnit.MILLISECONDS));
            assertTrue("unknown answer is logged at WARN with command, peer, and Hop-by-Hop",
                    warningMessages.stream().anyMatch(message -> message.contains(
                            "discarded uncorrelated answer cmd=300 peer=diameter-ra hbh=")
                            && message.contains("reason=unknown")));

            cscf.send(new SendDiameterRequest("cx-correlation", CX, 300,
                    "hss.correlation.test", "ra.test", Map.of(1, "alice@ra.test")));
            DiameterRequestEvent request = (DiameterRequestEvent) hssEvents.take();
            assertNotNull("request delivered", request);

            hss.send(answer("unrelated-session", request.hopByHopId(), request.endToEndId()));
            assertNull("matching Hop-by-Hop with an unknown Session-Id is not delivered",
                    cscfEvents.poll(150, TimeUnit.MILLISECONDS));
            assertTrue("session mismatch is warned, not routed to the pending session",
                    warningMessages.stream().anyMatch(message -> message.contains("reason=mismatched")));

            SendDiameterAnswer valid = answer("cx-correlation", request.hopByHopId(), request.endToEndId());
            hss.send(valid);
            assertNotNull("valid answer still matches after the rejected Session-Id",
                    (DiameterAnswerEvent) cscfEvents.take());
            hss.send(valid);
            assertNull("duplicate answer is discarded",
                    cscfEvents.poll(150, TimeUnit.MILLISECONDS));

            cscf.send(new SendDiameterRequest("cx-late", CX, 300,
                    "hss.correlation.test", "ra.test", Map.of(1, "alice@ra.test")));
            DiameterRequestEvent lateRequest = (DiameterRequestEvent) hssEvents.take();
            assertNotNull("late-answer request delivered", lateRequest);
            Thread.sleep(550L);
            hss.send(answer("cx-late", lateRequest.hopByHopId(), lateRequest.endToEndId()));
            assertNull("answer after request timeout is discarded",
                    cscfEvents.poll(200, TimeUnit.MILLISECONDS));
        } finally {
            logger.removeAppender(warningCapture);
            warningCapture.stop();
            cscf.stop();
            hss.stop();
        }
    }

    private static SendDiameterAnswer answer(String sessionId, long hbh, long ete) {
        return SendDiameterAnswer.ok(sessionId, CX, 300, hbh, ete, Map.of());
    }

    private static void assertExperimentalResult(DiameterAnswerEvent event, long resultCode) {
        var group = event.avpsStructured().stream().filter(avp -> avp.code() == 297).findFirst().orElseThrow();
        assertEquals(DiameterAvp.Type.GROUPED, group.type());
        assertEquals(VENDOR_3GPP, group.children().stream().filter(avp -> avp.code() == 266)
                .findFirst().orElseThrow().asUnsigned32());
        DiameterAvp code = group.children().stream().filter(avp -> avp.code() == 298).findFirst().orElseThrow();
        assertEquals(DiameterAvp.Type.UNSIGNED32, code.type());
        assertEquals(resultCode, code.asUnsigned32());
    }

    private static DiameterRaConfig config(String origin, int port) {
        DiameterRaConfig cfg = new DiameterRaConfig();
        cfg.setHost("127.0.0.1");
        cfg.setPort(port);
        cfg.setOriginHost(origin);
        cfg.setRealm("ra.test");
        cfg.setWatchdogTimeoutMs(0);
        return cfg;
    }

    private static final class Events implements RaBootstrapPort {
        private final BlockingQueue<SleeEvent> q = new LinkedBlockingQueue<>();

        @Override
        public ActivityHandle createActivityHandle(String id) {
            return () -> id;
        }

        @Override
        public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) {
            q.add(event);
        }

        SleeEvent take() throws InterruptedException {
            return q.poll(10, TimeUnit.SECONDS);
        }

        SleeEvent poll(long timeout, TimeUnit unit) throws InterruptedException {
            return q.poll(timeout, unit);
        }
    }

    private static final class Callbacks implements DiameterTransportCallbacks {
        @Override public void onPeerConnected(String peerId) { }
        @Override public void onPeerDisconnected(String peerId) { }
        @Override public void onMessage(String peerId, org.jdiameter.api.Message msg, MessageReplyWriter w) { }
    }
}
