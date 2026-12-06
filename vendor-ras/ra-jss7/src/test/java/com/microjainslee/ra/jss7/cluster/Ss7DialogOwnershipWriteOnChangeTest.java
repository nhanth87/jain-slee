/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.jss7.cluster;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import java.util.UUID;
import java.util.function.BooleanSupplier;

import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.cluster.RaDialogOwner;
import com.microjainslee.cluster.Ss7DialogClusterCaches;
import com.microjainslee.cluster.TcapDialogMeta;
import com.microjainslee.core.MicroSleeConfiguration;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The tracker replicates a dialog's owner and meta when they change, not on every event.
 * Each TC-CONTINUE and MAP event used to rewrite both for a new timestamp nobody reads:
 * ~13.5 replicated writes and ~29 KB of JGroups traffic per two-step USSD dialog (lab,
 * 2026-12-04), most of the CPU of a three-member cluster.
 */
public class Ss7DialogOwnershipWriteOnChangeTest {

    private ClusterManager manager;
    private Ss7DialogClusterCaches caches;
    private Ss7DialogOwnershipTracker tracker;

    @Before
    public void setUp() {
        String node = "ss7-" + UUID.randomUUID().toString().substring(0, 6);
        manager = new ClusterManager(MicroSleeConfiguration.builder().clusterEnabled(false).nodeId(node).build(), node);
        manager.start();
        caches = Ss7DialogClusterCaches.ensureCaches(manager);
        tracker = new Ss7DialogOwnershipTracker(node, "ra-jss7", 2, 147, caches);
    }

    @After
    public void tearDown() {
        manager.stop();
    }

    @Test
    public void eventsThatChangeNothingReplicateNothing() throws Exception {
        tracker.onDialogOpened("51", 51L, null, 1, 8, "Active", null);
        await(() -> caches.writesInFlight() == 0 && caches.metaCache().get("51") != null);
        RaDialogOwner owner = caches.getOwner("51");
        TcapDialogMeta meta = caches.metaCache().get("51");

        tracker.onDialogOpened("51", 51L, null, 1, 8, "Active", null);   // the MAP session's open
        for (int i = 0; i < 10; i++) {
            Thread.sleep(2);                                               // a later clock each time
            tracker.onDialogTouched("51", "Active", null, 0, 0);
        }
        await(() -> caches.writesInFlight() == 0);

        assertSame("owner not rewritten", owner, caches.getOwner("51"));
        assertSame("meta not rewritten", meta, caches.metaCache().get("51"));
    }

    @Test
    public void aRealChangeIsStillReplicated() throws Exception {
        tracker.onDialogOpened("52", 52L, null, 1, 8, "Active", null);
        await(() -> caches.writesInFlight() == 0 && caches.metaCache().get("52") != null);

        byte[] remoteOtid = {0x0a, 0x0b, 0x0c, 0x0d};
        tracker.onDialogTouched("52", "Active", remoteOtid, 0, 0);         // learnt the peer's OTID
        await(() -> caches.writesInFlight() == 0);

        assertArrayEquals(remoteOtid, caches.metaCache().get("52").remoteOtid());
        assertEquals("ownership untouched", manager.getNodeId(), caches.getOwner("52").ownerNodeId());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 10s");
            }
            Thread.sleep(20);
        }
    }
}
