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
 * ADR 0007 async consistency model: a dialog lease is ours locally at once, replicated
 * behind, and revoked when the cluster says someone else holds it.
 */
class RaDialogLeaseAsyncClaimTest {

    @TempDir
    Path tempDir;

    @Test
    void anAsyncClaimAllowsTransmitAtOnceAndReplicatesToThePeer() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("a"),
                "lease-async-" + System.nanoTime(), "la-1", "la-2", "la-w")) {
            RaDialogLeaseCaches node1 = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "ra-jss7", 60_000);
            RaDialogLeaseCaches node2 = RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "ra-jss7", 60_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "ra-jss7", 60_000);

            assertThat(node1.claimAsync("otid:7")).isTrue();
            assertThat(node1.mayTransmit("otid:7")).isTrue();       // no wait for replication

            await(() -> node2.lookup("otid:7") != null);
            assertThat(node2.lookup("otid:7").ownerNodeId()).isEqualTo("la-1");
            assertThat(node2.mayTransmit("otid:7")).isFalse();      // a peer's lease fences node 2
        }
    }

    @Test
    void anAsyncClaimOnALeaseHeldByALiveNodeIsRevokedWhenTheClusterAnswers() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("b"),
                "lease-revoke-" + System.nanoTime(), "lr-1", "lr-2", "lr-w")) {
            RaDialogLeaseCaches node1 = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "ra-jss7", 60_000);
            RaDialogLeaseCaches node2 = RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "ra-jss7", 60_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "ra-jss7", 60_000);
            assertThat(node2.tryClaim("otid:9")).isTrue();
            await(() -> node1.lookup("otid:9") != null);

            // node 1 believes it owns otid:9 for a moment, then learns otherwise.
            node1.claimAsync("otid:9");
            await(() -> !node1.mayTransmit("otid:9"));
            assertThat(node1.claimsRefused()).isEqualTo(1);
            assertThat(node1.lookup("otid:9").ownerNodeId()).isEqualTo("lr-2");
        }
    }

    /**
     * ra-jss7 claims a dialog from TC-BEGIN and again from the MAP session it creates.
     * The second claim replaced the local lease with a different value than the
     * replicated one, so the next renewal's CAS failed and revoked a lease that was
     * ours (lab, 2026-12-01: "renewal refused: no longer ours" on the owner itself;
     * the dialog's next send was fenced and the MSC timed it out).
     */
    @Test
    void aSecondClaimOfALeaseAlreadyHeldDoesNotBreakItsRenewal() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("d"),
                "lease-twice-" + System.nanoTime(), "lt-1", "lt-2", "lt-w")) {
            RaDialogLeaseCaches node1 = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "ra-jss7", 2_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "ra-jss7", 2_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "ra-jss7", 2_000);

            assertThat(node1.claimAsync("otid:13")).isTrue();
            Thread.sleep(5);                               // a later clock: a different lease value
            assertThat(node1.claimAsync("otid:13")).isTrue();
            await(() -> node1.lookup("otid:13") != null);
            long firstExpiry = node1.lookup("otid:13").leaseExpiresAtEpochMs();

            Thread.sleep(1_100);                           // past half the TTL: due for renewal
            assertThat(node1.heartbeat()).isEqualTo(1);
            await(() -> node1.lookup("otid:13").leaseExpiresAtEpochMs() > firstExpiry);

            assertThat(node1.claimsRefused()).isZero();
            assertThat(node1.mayTransmit("otid:13")).isTrue();
        }
    }

    @Test
    void releaseRemovesTheReplicatedLease() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("c"),
                "lease-release-" + System.nanoTime(), "lx-1", "lx-2", "lx-w")) {
            RaDialogLeaseCaches node1 = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "ra-jss7", 60_000);
            RaDialogLeaseCaches node2 = RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "ra-jss7", 60_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "ra-jss7", 60_000);
            node1.claimAsync("otid:11");
            node1.release("otid:11");              // ordered after the claim: never resurrected
            await(() -> node2.lookup("otid:11") == null && node1.lookup("otid:11") == null);
            Thread.sleep(300);
            assertThat(node2.lookup("otid:11")).isNull();
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 20s");
            }
            Thread.sleep(50);
        }
    }
}
