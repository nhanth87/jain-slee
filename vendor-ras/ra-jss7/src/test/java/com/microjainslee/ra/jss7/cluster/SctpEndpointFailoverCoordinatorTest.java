/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */
package com.microjainslee.ra.jss7.cluster;

import static org.junit.Assert.*;

import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.cluster.ClusterWitness;
import com.microjainslee.cluster.InProcessCluster;
import com.microjainslee.cluster.SctpEndpointLease;
import com.microjainslee.cluster.Ss7DialogClusterCaches;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.LogManager;
import org.infinispan.partitionhandling.AvailabilityException;
import org.infinispan.partitionhandling.AvailabilityMode;
import org.jgroups.util.UUID;
import org.infinispan.remoting.transport.jgroups.JGroupsAddress;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SctpEndpointFailoverCoordinatorTest {
    private static final String E = "127.0.0.31:28011";
    private static final String X = "127.0.0.32:28012";
    private static final String Y = "127.0.0.33:28013";
    private static final List<String> BOTH = List.of(E, X);

    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void splitFencesMinorityAndHealHandsBackAfterClosing() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b", "w")) {
            ClusterWitness.start(cluster.node(2), List.of("ra-jss7"));
            var wire = new Wire();
            try (var a = new Node(cluster.node(0), wire, BOTH, List.of(E));
                 var b = new Node(cluster.node(1), wire, BOTH, List.of(X))) {
                a.start();
                b.start();
                await(() -> wire.is("a", E, 0) && wire.is("b", X, 0));

                cluster.isolate(0);
                await(() -> cluster.viewSize(0) == 1 && cluster.viewSize(1) == 2);
                await(() -> !a.binder.isServing(E));
                assertTrue(a.fenced(E));
                assertThrows(AvailabilityException.class, () -> a.cache.tryPutEndpointLeaseIfAbsent(
                        new SctpEndpointLease(Y, "a", 0, 0)));
                await(() -> wire.is("b", E, 1));
                assertTrue(wire.is("b", X, 0));

                cluster.heal(0);
                await(() -> wire.is("a", E, 2));
                assertEquals(List.of("a+0", "a-0", "b+1", "b-1", "a+2"), wire.events(E));
                assertEquals(1L, b.counter("handbacks"));
                assertFalse(a.fenced(E));
                assertTrue(wire.is("b", X, 0));
                assertEquals(0, wire.overlaps.get());
            }
        }
    }

    @Test
    public void withoutWitnessNeitherSideCanClaimAndBothReleaseAllLinks() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            var wire = new Wire();
            try (var a = new Node(cluster.node(0), wire, List.of(E, X, Y), List.of(E));
                 var b = new Node(cluster.node(1), wire, List.of(E, X, Y), List.of(X))) {
                // A restarted while still holding Y after an earlier takeover.
                a.cache.putEndpointLease(SctpEndpointLease.firstClaim(Y, "previous-node", member(cluster.node(1)), 0)
                        .transferTo("a", member(cluster.node(0)), 1));
                a.start();
                b.start();
                await(() -> wire.is("a", E, 0) && wire.is("b", X, 0) && wire.is("a", Y, 1));
                cluster.isolate(0);
                await(() -> cluster.viewSize(0) == 1 && cluster.viewSize(1) == 1);
                await(() -> wire.active.isEmpty());
                for (var n : List.of(a, b)) {
                    await(() -> n.cache.endpointLeaseCache().getAdvancedCache().getAvailability()
                            == AvailabilityMode.DEGRADED_MODE);
                    var prior = new SctpEndpointLease(E, "a", 0, 0);
                    assertThrows(AvailabilityException.class, () -> n.cache.tryClaimEndpointLease(prior, "b", 1));
                }
                cluster.heal(0);
                await(() -> wire.is("a", E, 0) && wire.is("b", X, 0) && wire.is("a", Y, 1));
                assertEquals(List.of("a+0", "a-0", "a+0"), wire.events(E));
                assertEquals(List.of("b+0", "b-0", "b+0"), wire.events(X));
                assertEquals(List.of("a+1", "a-1", "a+1"), wire.events(Y));
            }
        }
    }

    @Test
    public void lateActivationReadsCurrentGenerationAndBindFailureIsRetried() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            var wire = new Wire();
            try (var a = new Node(cluster.node(0), wire, BOTH, List.of(E))) {
                Ss7DialogClusterCaches b = Ss7DialogClusterCaches.ensureCaches(cluster.node(1));
                var prior = SctpEndpointLease.firstClaim(E, "a", member(cluster.node(0)), 1);
                assertTrue(b.tryPutEndpointLeaseIfAbsent(prior));
                var releaseExecutor = new CountDownLatch(1);
                a.executor.execute(() -> awaitLatch(releaseExecutor));
                try {
                    a.start();
                    var next = prior.transferTo("b", member(cluster.node(1)), 2);
                    assertTrue(b.endpointLeaseCache().replace(E, prior, next));
                    a.binder.failNext.set(1);
                } finally {
                    releaseExecutor.countDown();
                }
                await(() -> member(cluster.node(0)).equals(b.getEndpointLease(E).returnMemberId()));
                assertTrue(wire.events(E).isEmpty());
                var handback = b.getEndpointLease(E);
                assertTrue(b.endpointLeaseCache().replace(E, handback,
                        handback.transferTo("a", member(cluster.node(0)), 3)));
                await(() -> wire.is("a", E, 2));
                assertTrue(a.binder.retryDelayMs() >= 200);
                await(() -> a.counter("bindFailures") == 1);
                assertEquals(List.of("a+2"), wire.events(E));
            }
        }
    }

    @Test
    public void memberLossTakesOverAndReturningOwnerCanRecoverIfSurvivorDies() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b", "w")) {
            ClusterWitness.start(cluster.node(2), List.of("ra-jss7"));
            var wire = new Wire();
            try (var b = new Node(cluster.node(1), wire, BOTH, List.of(X))) {
                // A owned E before the loss. Start B after the loss as well: no callback is required.
                var aCache = Ss7DialogClusterCaches.ensureCaches(cluster.node(0));
                aCache.putEndpointLease(SctpEndpointLease.firstClaim(E, "a", member(cluster.node(0)), 0));
                long start = System.nanoTime();
                cluster.kill(0);
                b.start();
                await(() -> wire.is("b", E, 1));
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                LogManager.getLogger(getClass()).warn("SCTP coordinator member-stop to activation: {} ms", elapsed);
                // B never knew where A listened, so it waits the full grace (1.6 s) on top of joining.
                assertTrue("member-stop to activation was " + elapsed + " ms", elapsed < 8_000);

                cluster.restart(0);
                try (var a = new Node(cluster.node(0), wire, BOTH, List.of(E))) {
                    var entered = new CountDownLatch(1);
                    var release = new CountDownLatch(1);
                    b.binder.beforeDeactivate = () -> { entered.countDown(); awaitLatch(release); };
                    a.start();
                    try {
                        assertTrue(entered.await(10, TimeUnit.SECONDS));
                        assertEquals("b", a.cache.getEndpointLease(E).ownerNodeId());
                        assertTrue(b.binder.isServing(E));
                        assertFalse(a.binder.isServing(E));
                        // Lost transport/cache mid-hand-back; simulate OS socket teardown.
                        cluster.kill(1);
                        wire.down("b", E);
                        wire.down("b", X);
                    } finally {
                        release.countDown();
                    }
                    await(() -> wire.is("a", E, 2));
                    assertEquals(0, wire.overlaps.get());
                }
            }
        }
    }

    /** The owner's process is gone (its port refuses): no grace. Cut off but alive: full grace. */
    @Test
    public void deadProcessSkipsTheGraceAndCutOffOwnerDoesNot() throws Exception {
        long dead = lossToTakeoverMs(true);
        assertTrue("dead owner: " + dead + " ms", dead < 1_000);
        long cutOff = lossToTakeoverMs(false);
        assertTrue("cut-off owner: " + cutOff + " ms", cutOff >= 1_500);
    }

    private long lossToTakeoverMs(boolean dead) throws Exception {
        try (InProcessCluster cluster = cluster("a", "b", "w")) {
            ClusterWitness.start(cluster.node(2), List.of("ra-jss7"));
            var wire = new Wire();
            try (var a = new Node(cluster.node(0), wire, BOTH, List.of(E));
                 var b = new Node(cluster.node(1), wire, BOTH, List.of(X))) {
                a.start();
                b.start();
                await(() -> wire.is("a", E, 0) && wire.is("b", X, 0));
                if (dead) {
                    a.executor.shutdownNow();              // the process is gone with its sockets
                    wire.down("a", E);
                    cluster.kill(0);
                } else {
                    cluster.isolate(0);
                }
                await(() -> cluster.viewSize(1) == 2);
                long lost = System.nanoTime();
                await(() -> wire.is("b", E, 1));
                assertEquals(0, wire.overlaps.get());
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lost);
            }
        }
    }

    /** A replica that no merge repaired says the link is ours; the majority says it is not. */
    @Test
    public void aStaleReplicaNeverOpensALink() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b", "w")) {
            ClusterWitness.start(cluster.node(2), List.of("ra-jss7"));
            var wire = new Wire();
            try (var b = new Node(cluster.node(1), wire, BOTH, List.of(X, E))) {
                b.start();
                await(() -> wire.is("b", E, 0) && wire.is("b", X, 0));
                try (var a = new Node(cluster.node(0), wire, BOTH, List.of(E))) {
                    a.cache.endpointLeaseCache().getAdvancedCache()
                            .withFlags(org.infinispan.context.Flag.CACHE_MODE_LOCAL)
                            .put(E, SctpEndpointLease.firstClaim(E, "a", member(cluster.node(0)), 1));
                    a.start();
                    await(() -> a.counter("unconfirmed") >= 3);
                    assertFalse(a.binder.isServing(E));
                    assertTrue(wire.is("b", E, 0));
                    assertEquals(0, wire.overlaps.get());
                }
            }
        }
    }

    /** Planned maintenance: the last node left alone by orderly leaves keeps serving. */
    @Test
    public void nodeLeftAloneByOrderlyLeavesKeepsServingButALoneColdStartDoesNot() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b", "w")) {
            ClusterWitness.start(cluster.node(2), List.of("ra-jss7"));
            var wire = new Wire();
            try (var b = new Node(cluster.node(1), wire, BOTH, List.of(X))) {
                try (var a = new Node(cluster.node(0), wire, BOTH, List.of(E))) {
                    a.start();
                    b.start();
                    await(() -> wire.is("a", E, 0) && wire.is("b", X, 0));
                }
                await(() -> wire.is("b", E, 2));           // released by A, no grace
                cluster.kill(0);
                await(() -> cluster.viewSize(1) == 2);
                Thread.sleep(1_500);                      // state transfer settles
                cluster.kill(2);
                await(() -> cluster.viewSize(1) == 1);
                Thread.sleep(1_000);
                assertTrue(wire.is("b", X, 0));
                assertTrue(wire.is("b", E, 2));
            }
        }
        try (InProcessCluster cluster = cluster("solo")) {
            var wire = new Wire();
            try (var solo = new Node(cluster.node(0), wire, BOTH, List.of(E))) {
                solo.start();
                Thread.sleep(1_500);
                assertTrue(wire.active.isEmpty());
            }
        }
    }

    @Test
    public void multipleOwnLinksStartOnlyAfterSecondVoterAndInvalidTopologyIsRejected() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            var wire = new Wire();
            try (var a = new Node(cluster.node(0), wire, List.of(E, X, Y), List.of(E, X))) {
                assertThrows(IllegalArgumentException.class, () -> new SctpEndpointFailoverCoordinator(
                        List.of(E), List.of(X), a.cache, cluster.node(0), a.binder, a.executor, 100, 750, false));
                a.start();
                a.executor.submit(() -> { }).get(2, TimeUnit.SECONDS);
                assertTrue(wire.active.isEmpty());
                var b = Ss7DialogClusterCaches.ensureCaches(cluster.node(1));
                await(() -> wire.is("a", E, 0) && wire.is("a", X, 0));
                assertNull(b.getEndpointLease(Y));
            }
        }
    }

    private InProcessCluster cluster(String... members) throws Exception {
        Path dir = folder.newFolder().toPath();
        return new InProcessCluster(dir, "ep-" + System.nanoTime(), members);
    }

    private static String member(ClusterManager manager) {
        return ((UUID) ((JGroupsAddress) manager.getCacheManager().getAddress()).getJGroupsAddress()).toStringLong();
    }

    private static final class Node implements AutoCloseable {
        final Ss7DialogClusterCaches cache;
        final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        final Binder binder;
        final SctpEndpointFailoverCoordinator coordinator;

        Node(ClusterManager manager, Wire wire, List<String> endpoints, List<String> home) {
            cache = Ss7DialogClusterCaches.ensureCaches(manager);
            binder = new Binder(manager.getNodeId(), wire);
            coordinator = new SctpEndpointFailoverCoordinator(endpoints, home, cache, manager, binder,
                    executor, 100, 1_600, false);
        }

        void start() { coordinator.start(); }

        boolean fenced(String endpoint) {
            var endpoints = (Map<?, ?>) coordinator.status().get("endpoints");
            return (Boolean) ((Map<?, ?>) endpoints.get(endpoint)).get("fenced");
        }

        long counter(String key) { return (Long) ((Map<?, ?>) coordinator.status().get("counters")).get(key); }

        @Override public void close() {
            try {
                if (!executor.isShutdown()) {
                    coordinator.stop();
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static final class Wire {
        record Serving(String node, long generation) { }
        final Map<String, Serving> active = new ConcurrentHashMap<>();
        final Map<String, ConcurrentLinkedQueue<String>> log = new ConcurrentHashMap<>();
        final AtomicInteger overlaps = new AtomicInteger();

        synchronized void up(String node, String ep, long generation) {
            if (active.putIfAbsent(ep, new Serving(node, generation)) != null) {
                overlaps.incrementAndGet();
                throw new IllegalStateException("Double bind on " + ep);
            }
            log.computeIfAbsent(ep, k -> new ConcurrentLinkedQueue<>()).add(node + "+" + generation);
        }

        synchronized void down(String node, String ep) {
            var old = active.get(ep);
            if (old != null && node.equals(old.node())) {
                log.get(ep).add(node + "-" + old.generation());
                active.remove(ep);
            }
        }

        synchronized List<String> events(String ep) { return List.copyOf(log.getOrDefault(ep, new ConcurrentLinkedQueue<>())); }
        boolean is(String node, String ep, long generation) { return new Serving(node, generation).equals(active.get(ep)); }
    }

    private static final class Binder implements SctpEndpointBinder {
        final String node;
        final Wire wire;
        final AtomicInteger failNext = new AtomicInteger();
        volatile Runnable beforeDeactivate = () -> { };
        long failedAt;
        long boundAt;

        Binder(String node, Wire wire) { this.node = node; this.wire = wire; }

        @Override public void activate(String ep, long generation) {
            if (failNext.getAndSet(0) != 0) {
                failedAt = System.nanoTime();
                throw new IllegalStateException("transient bind failure");
            }
            boundAt = System.nanoTime();
            wire.up(node, ep, generation);
        }

        @Override public void deactivate(String ep) {
            beforeDeactivate.run();
            wire.down(node, ep);
        }

        @Override public boolean isServing(String ep) {
            var serving = wire.active.get(ep);
            return serving != null && node.equals(serving.node());
        }

        long retryDelayMs() { return TimeUnit.NANOSECONDS.toMillis(boundAt - failedAt); }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(55);
        while (!condition.getAsBoolean()) {
            assertTrue("timed out waiting for endpoint condition", System.nanoTime() - deadline < 0);
            Thread.sleep(20);
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
