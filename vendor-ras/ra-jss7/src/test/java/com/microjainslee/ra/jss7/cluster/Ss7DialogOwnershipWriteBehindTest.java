/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.jss7.cluster;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.cluster.Ss7DialogClusterCaches;
import com.microjainslee.cluster.TcapDialogMeta;
import com.microjainslee.core.MicroSleeConfiguration;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * With replication deferred the tracker changes only its own tables and says which
 * dialog changed; a write-behind lane replicates from its own thread. The thread
 * handling the dialog issues no cluster write, and a dialog that ends before the lane
 * gets to it is never in the cluster.
 */
public class Ss7DialogOwnershipWriteBehindTest {

    private ClusterManager manager;
    private Ss7DialogClusterCaches caches;
    private Ss7DialogOwnershipTracker tracker;
    private final List<String> changed = new ArrayList<>();

    @Before
    public void setUp() {
        String node = "ss7-" + UUID.randomUUID().toString().substring(0, 6);
        manager = new ClusterManager(MicroSleeConfiguration.builder().clusterEnabled(false).nodeId(node).build(), node);
        manager.start();
        caches = Ss7DialogClusterCaches.ensureCaches(manager);
        tracker = new Ss7DialogOwnershipTracker(node, "ra-jss7", 2, 147, caches);
        tracker.deferReplication(changed::add);
    }

    @After
    public void tearDown() {
        manager.stop();
    }

    @Test
    public void openingADialogWritesNothingToTheClusterAndReportsTheChange() throws Exception {
        tracker.onDialogOpened("61", 61L, null, 1, 8, "Active", null);
        Thread.sleep(200);

        assertEquals(List.of("61"), changed);
        assertEquals(0, caches.writesInFlight());
        assertNull(caches.getOwner("61"));
        assertNull(caches.metaCache().get("61"));
        assertTrue("owned locally at once", tracker.tracksLocally("61"));
        assertEquals(manager.getNodeId(), tracker.lookupOwner("61").orElseThrow().ownerNodeId());
    }

    @Test
    public void theLaneReplicatesOwnerAndMetaAndOnlyWhatChangedAfterwards() throws Exception {
        tracker.onDialogOpened("62", 62L, null, 1, 8, "Active", null);

        TcapDialogMeta first = tracker.replicate("62", null);
        await(() -> caches.writesInFlight() == 0 && caches.metaCache().get("62") != null);
        assertNotNull(first);
        assertEquals(manager.getNodeId(), caches.getOwner("62").ownerNodeId());
        TcapDialogMeta replicated = caches.metaCache().get("62");

        tracker.onDialogTouched("62", "Active", null, 0, 0);            // nothing changed
        assertSame(first, tracker.replicate("62", first));
        await(() -> caches.writesInFlight() == 0);
        assertSame("meta not rewritten", replicated, caches.metaCache().get("62"));

        byte[] remoteOtid = {0x0a, 0x0b, 0x0c, 0x0d};
        tracker.onDialogTouched("62", "Active", remoteOtid, 0, 0);      // learnt the peer's OTID
        TcapDialogMeta second = tracker.replicate("62", first);
        await(() -> caches.writesInFlight() == 0 && caches.metaCache().get("62") != replicated);
        assertNotNull(second.remoteOtid());
    }

    @Test
    public void aDialogClosedBeforeTheLaneReplicatedItLeavesNothingBehind() throws Exception {
        tracker.onDialogOpened("63", 63L, null, 1, 8, "Active", null);
        tracker.onDialogClosed("63");

        assertNull("nothing to replicate any more", tracker.replicate("63", null));
        Thread.sleep(200);
        assertEquals(0, caches.writesInFlight());
        assertNull(caches.getOwner("63"));
        assertNull(caches.metaCache().get("63"));
    }

    @Test
    public void theLaneRemovesWhatItReplicated() throws Exception {
        tracker.onDialogOpened("64", 64L, null, 1, 8, "Active", null);
        tracker.replicate("64", null);
        await(() -> caches.writesInFlight() == 0 && caches.getOwner("64") != null);

        tracker.onDialogClosed("64");
        assertNotNull("closing does not remove: the lane does", caches.getOwner("64"));
        tracker.removeReplicated("64");
        await(() -> caches.writesInFlight() == 0 && caches.getOwner("64") == null);

        assertNull(caches.metaCache().get("64"));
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
