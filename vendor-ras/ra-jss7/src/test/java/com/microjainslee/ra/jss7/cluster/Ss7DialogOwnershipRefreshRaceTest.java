/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.jss7.cluster;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.UUID;
import java.util.function.BooleanSupplier;

import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.cluster.RaDialogOwner;
import com.microjainslee.cluster.Ss7DialogClusterCaches;
import com.microjainslee.core.MicroSleeConfiguration;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * TCAP ingress and MAP callbacks touch the same dialog on parallel threads. The refresh
 * CAS that loses to another thread <em>of this node</em> must not be read as "another
 * node took the dialog over": that dropped the local owner (lab, 2026-12-01: hundreds of
 * "no longer owned here (now ss7-1)" on ss7-1 itself).
 */
public class Ss7DialogOwnershipRefreshRaceTest {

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
    public void aRefreshLostToAnotherThreadOfThisNodeKeepsTheDialog() throws Exception {
        tracker.onDialogOpened("42", 42L, null, 1, 8, "Active", null);
        await(() -> caches.getOwner("42") != null);
        // Another thread of this node refreshed first: same owner, newer timestamp.
        RaDialogOwner fresher = new RaDialogOwner("42", manager.getNodeId(), "ra-jss7", 0L,
                System.currentTimeMillis() + 1_000);
        caches.putOwner(fresher);

        tracker.onDialogTouched("42", "Active", null, 1, 8);   // CAS on the stale record fails
        await(() -> caches.writesInFlight() == 0);

        assertTrue("still owned locally", tracker.lookupOwner("42").isPresent());
        assertEquals(manager.getNodeId(), tracker.lookupOwner("42").get().ownerNodeId());
    }

    @Test
    public void aRefreshRefusedBecauseAnotherNodeTookOverDropsTheDialog() throws Exception {
        tracker.onDialogOpened("43", 43L, null, 1, 8, "Active", null);
        await(() -> caches.getOwner("43") != null);
        caches.putOwner(new RaDialogOwner("43", "ss7-other", "ra-jss7", 1L, System.currentTimeMillis()));

        tracker.onDialogTouched("43", "Active", null, 1, 8);
        await(() -> caches.writesInFlight() == 0);

        assertFalse("taken over: never written back over the new owner",
                manager.getNodeId().equals(caches.getOwner("43").ownerNodeId()));
        assertEquals("ss7-other", tracker.lookupOwner("43").map(RaDialogOwner::ownerNodeId).orElse("ss7-other"));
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
