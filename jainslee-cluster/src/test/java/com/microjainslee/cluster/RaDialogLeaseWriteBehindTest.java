/*
 * micro-jainslee 1.2.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Write-behind leases: a dialog's lease is held locally at once and reaches the cluster
 * only when its write-behind lane publishes it. A dialog that ends first costs no
 * cluster write.
 */
class RaDialogLeaseWriteBehindTest {

    @TempDir
    Path tempDir;

    @Test
    void aLocalClaimAllowsTransmitAndWritesNothingUntilPublished() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("a"),
                "lease-wb-" + System.nanoTime(), "wa-1", "wa-2", "wa-w")) {
            RaDialogLeaseCaches node1 = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "ra-jss7", 60_000);
            RaDialogLeaseCaches node2 = RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "ra-jss7", 60_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "ra-jss7", 60_000);

            assertThat(node1.claimLocal("otid:21")).isTrue();
            assertThat(node1.mayTransmit("otid:21")).isTrue();
            Thread.sleep(300);
            assertThat(node2.lookup("otid:21")).isNull();          // not replicated

            node1.publish("otid:21");
            await(() -> node2.lookup("otid:21") != null);
            assertThat(node2.lookup("otid:21").ownerNodeId()).isEqualTo("wa-1");
            assertThat(node1.mayTransmit("otid:21")).isTrue();
        }
    }

    @Test
    void aLeaseReleasedBeforeItWasPublishedNeverReachesTheCluster() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("b"),
                "lease-wb-short-" + System.nanoTime(), "wb-1", "wb-2", "wb-w")) {
            RaDialogLeaseCaches node1 = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "ra-jss7", 60_000);
            RaDialogLeaseCaches node2 = RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "ra-jss7", 60_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "ra-jss7", 60_000);

            node1.claimLocal("otid:22");
            node1.release("otid:22");
            node1.publish("otid:22");                              // the lane gets to it too late
            Thread.sleep(300);

            assertThat(node1.leaseCount()).isZero();
            assertThat(node2.leaseCount()).isZero();
        }
    }

    @Test
    void aPublishedLeaseIsRemovedOnRelease() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("c"),
                "lease-wb-rel-" + System.nanoTime(), "wc-1", "wc-2", "wc-w")) {
            RaDialogLeaseCaches node1 = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "ra-jss7", 60_000);
            RaDialogLeaseCaches node2 = RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "ra-jss7", 60_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "ra-jss7", 60_000);

            node1.claimLocal("otid:23");
            node1.publish("otid:23");
            await(() -> node2.lookup("otid:23") != null);
            node1.release("otid:23");
            await(() -> node2.lookup("otid:23") == null && node1.lookup("otid:23") == null);
        }
    }

    /** A lease its lane never published must not be "renewed": there is nothing to replace. */
    @Test
    void theHeartbeatPublishesALeaseStillUnpublishedAtHalfItsTtl() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("d"),
                "lease-wb-hb-" + System.nanoTime(), "wd-1", "wd-2", "wd-w")) {
            RaDialogLeaseCaches node1 = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "ra-jss7", 2_000);
            RaDialogLeaseCaches node2 = RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "ra-jss7", 2_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "ra-jss7", 2_000);

            node1.claimLocal("otid:24");
            Thread.sleep(1_100);                                   // past half the TTL
            node1.heartbeat();
            await(() -> node2.lookup("otid:24") != null);

            assertThat(node1.claimsRefused()).isZero();
            assertThat(node1.mayTransmit("otid:24")).isTrue();
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 15s");
            }
            Thread.sleep(20);
        }
    }
}
