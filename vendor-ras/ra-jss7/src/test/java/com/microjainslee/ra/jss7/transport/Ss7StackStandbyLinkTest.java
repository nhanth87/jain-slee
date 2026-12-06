/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */
package com.microjainslee.ra.jss7.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.junit.After;
import org.junit.Test;
import org.restcomm.protocols.ss7.config.Ss7Config;
import org.restcomm.protocols.ss7.config.Ss7ConfigLoader;

/**
 * SCTP endpoint takeover on a real jSS7 stack over kernel SCTP (NETTY_KERNEL).
 *
 * <pre>
 *   peer (IPSP client, AS loadshare over 2 links)      node (IPSP server)
 *     toE  127.0.0.30:28101 ──▶ 127.0.0.31:28011  E    standby: wired, NOT bound until takeover
 *     toX  127.0.0.30:28102 ──▶ 127.0.0.32:28012  X    own link, bound at start
 * </pre>
 */
public class Ss7StackStandbyLinkTest {

    private static final String E = "127.0.0.31:28011";

    private Ss7Stack peer;
    private Ss7Stack node;

    @After
    public void tearDown() {
        if (node != null) {
            node.stop();
        }
        if (peer != null) {
            peer.stop();
        }
    }

    @Test
    public void standbyLinkIsWiredButNotBoundUntilActivated() throws Exception {
        node = new Ss7Stack(nodeConfig("standby-node"), List.of(standbyE()));
        node.start();
        peer = new Ss7Stack(peerConfig("standby-peer"));
        peer.start();

        await(() -> up(peer, "toX"), "own link X up");
        assertEquals(List.of("127.0.0.32:28012"), node.ownEndpoints());
        // Nothing listens on E: the peer keeps retrying, its association stays down.
        Thread.sleep(1500);
        assertFalse("E must not be bound before the takeover", up(peer, "toE"));

        assertEquals(Ss7Stack.StandbyActivation.ACTIVATED, node.activateStandbyLink(E));
        await(() -> up(peer, "toE"), "peer association to E up after takeover");
        await(() -> up(node, "E"), "node side of E up");
        assertEquals(Ss7Stack.StandbyActivation.ALREADY_ACTIVE, node.activateStandbyLink(E));
        assertEquals(Ss7Stack.StandbyActivation.NO_STANDBY_LINK, node.activateStandbyLink("127.0.0.99:1"));
    }

    @Test
    public void stopLeavesNoStandbyLinkInThePersistedSctpState() throws Exception {
        node = new Ss7Stack(nodeConfig("standby-persist"), List.of(standbyE()));
        node.start();
        node.activateStandbyLink(E);
        node.stop();
        node = null;

        Path persisted = Path.of(System.getProperty("user.dir"), "standby-persist-sctp_sctp.xml");
        assertTrue("jSS7 writes its SCTP state on stop: " + persisted, Files.exists(persisted));
        String xml = Files.readString(persisted);
        assertFalse("standby server persisted: " + xml, xml.contains("E-srv"));
        assertTrue("own server persisted as usual", xml.contains("X-srv"));
    }

    @Test
    public void standbyLinkJoiningAnUnknownApplicationServerFailsTheStart() throws Exception {
        node = new Ss7Stack(nodeConfig("standby-noas"), List.of(new StandbyLink(standbyE().link(), "AS9")));
        try {
            node.start();
            fail("start must refuse a standby link whose AS does not exist");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("AS9"));
        }
        assertFalse(node.isStarted());
        node = null;
    }

    @Test(expected = IllegalArgumentException.class)
    public void standbyLinkRepeatingAnOwnEndpointIsRejected() {
        Ss7Config.Link sameAsX = new Ss7Config.Link("X2", "127.0.0.32:28012", "127.0.0.30:28102",
                List.of(), "sctp", "server", null, null, null);
        new Ss7Stack(nodeConfig("standby-dup"), List.of(new StandbyLink(sameAsX, "AS1")));
    }

    @Test
    public void flatConfigDerivesStandbyLinksFromTheOtherClusterEndpoints() {
        var cfg = new com.microjainslee.ra.jss7.Ss7RaConfig()
                .peerIp("10.0.0.9").peerPort(2905)
                .sctpLocalEndpoints(List.of("10.0.0.1:2905", "10.0.0.2:2905"))
                .sctpEndpointIndex(0);
        List<StandbyLink> standby = Ss7Stack.standbyLinksFor(cfg);
        assertEquals(1, standby.size());
        assertEquals("10.0.0.2:2905", standby.get(0).endpoint());
        assertEquals("10.0.0.9:2905", standby.get(0).link().peer());
        assertEquals("AS1", standby.get(0).applicationServer());
        assertFalse(standby.get(0).isServer());
    }

    private static StandbyLink standbyE() {
        return new StandbyLink(new Ss7Config.Link("E", E, "127.0.0.30:28101",
                List.of(), "sctp", "server", null, null, null), "AS1");
    }

    private static boolean up(Ss7Stack stack, String association) {
        for (Map<String, Object> a : stack.associationDetails()) {
            if (association.equals(a.get("name"))) {
                return Boolean.TRUE.equals(a.get("up"));
            }
        }
        return false;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting for: " + what);
            }
            Thread.sleep(100);
        }
    }

    private static Ss7Config nodeConfig(String name) {
        return Ss7ConfigLoader.parse("""
                {
                  "stackName": "%s",
                  "protocols": { "map": true, "cap": false },
                  "sctp": { "backend": "NETTY_KERNEL", "connectDelay": 500, "workerThreads": 2,
                    "links": [ { "name": "X", "type": "server",
                                 "local": "127.0.0.32:28012", "peer": "127.0.0.30:28102" } ] },
                  "m3ua": { "deliveryThreads": 2,
                    "as": [ { "name": "AS1", "mode": "loadshare", "functionality": "ipsp", "ipsp": "server",
                              "routingContext": 101, "links": ["X"] } ],
                    "routes": [ { "to": { "dpc": 1, "opc": 2, "si": 3 }, "via": "AS1" } ] },
                  "sccp": { "localPoints": [ { "pc": 2, "networkIndicator": "national", "reachablePointCodes": [1] } ],
                    "routing": [ { "from": "remote", "match": { "gt": "*/" }, "to": { "pc": 2 } },
                                 { "from": "local",  "match": { "gt": "*/" }, "to": { "pc": 1 } } ] },
                  "tcap": { "dialogIdleTimeout": 30000, "invokeTimeout": 15000, "maxDialogs": 1000 },
                  "services": [ { "name": "ussd", "ssn": 147, "protocol": "map" } ]
                }
                """.formatted(name));
    }

    private static Ss7Config peerConfig(String name) {
        return Ss7ConfigLoader.parse("""
                {
                  "stackName": "%s",
                  "protocols": { "map": true, "cap": false },
                  "sctp": { "backend": "NETTY_KERNEL", "connectDelay": 500, "workerThreads": 2,
                    "links": [ { "name": "toE", "local": "127.0.0.30:28101", "peer": "127.0.0.31:28011" },
                               { "name": "toX", "local": "127.0.0.30:28102", "peer": "127.0.0.32:28012" } ] },
                  "m3ua": { "deliveryThreads": 2,
                    "as": [ { "name": "AS1", "mode": "loadshare", "functionality": "ipsp", "ipsp": "client",
                              "routingContext": 101, "links": ["toE", "toX"] } ],
                    "routes": [ { "to": { "dpc": 2, "opc": 1, "si": 3 }, "via": "AS1" } ] },
                  "sccp": { "localPoints": [ { "pc": 1, "networkIndicator": "national", "reachablePointCodes": [2] } ],
                    "routing": [ { "from": "remote", "match": { "gt": "*/" }, "to": { "pc": 1 } },
                                 { "from": "local",  "match": { "gt": "*/" }, "to": { "pc": 2 } } ] },
                  "tcap": { "dialogIdleTimeout": 30000, "invokeTimeout": 15000, "maxDialogs": 1000 },
                  "services": [ { "name": "msc", "ssn": 8, "protocol": "map" } ]
                }
                """.formatted(name));
    }
}
