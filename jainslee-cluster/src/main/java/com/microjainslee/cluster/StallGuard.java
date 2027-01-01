/*
 * micro-jainslee 1.1.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */


package com.microjainslee.cluster;

import java.io.Serializable;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.remoting.transport.Address;
import org.infinispan.remoting.transport.jgroups.JGroupsAddress;
import org.jgroups.util.UUID;

/**
 * A process that was frozen (SIGSTOP, a long GC or swap stall) wakes up with the view and
 * the leases it had before, while the others may have excluded it and taken over. This
 * guard makes it distrust itself from the first instruction after such a gap until a
 * majority of its view confirms that it is still a member.
 *
 * <p>{@link #suspect()} reads two volatiles and the monotonic clock; it is called per
 * transmit. It does not depend on the guard's own thread having run since the wake-up.
 * A virtual machine whose clocks stop together with it is not covered.
 */
final class StallGuard implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger(StallGuard.class);
    private static final long BEAT_MS = 100;
    private static final long CONFIRM_TIMEOUT_MS = 500;

    private final EmbeddedCacheManager manager;
    private final long limitNanos;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean confirming = new AtomicBoolean();
    private final AtomicLong stalls = new AtomicLong();
    private volatile long lastBeat = System.nanoTime();
    private volatile boolean suspect;
    private volatile long epoch;

    StallGuard(EmbeddedCacheManager manager, String nodeId, long limitMs) {
        this.manager = manager;
        this.limitNanos = TimeUnit.MILLISECONDS.toNanos(limitMs);
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cluster-stall-guard-" + nodeId);
            t.setDaemon(true);
            t.setPriority(Thread.MAX_PRIORITY);
            return t;
        });
        executor.scheduleWithFixedDelay(this::beat, BEAT_MS, BEAT_MS, TimeUnit.MILLISECONDS);
    }

    boolean suspect() {
        if (executor.isShutdown()) {
            return false;                  // stopped with the cluster, nothing left to fence
        }
        return suspect || System.nanoTime() - lastBeat > limitNanos;
    }

    long stalls() {
        return stalls.get();
    }

    private void beat() {
        if (manager.getStatus().isTerminated()) {
            executor.shutdown();
            return;
        }
        try {
            long gap = System.nanoTime() - lastBeat;
            if (gap > limitNanos) {
                stalled(TimeUnit.NANOSECONDS.toMillis(gap));
            }
            lastBeat = System.nanoTime();
            if (suspect) {
                confirm();
            }
        } catch (RuntimeException e) {
            LOG.debug("stall guard: {}", e.toString());
        }
    }

    /** Order matters: {@code suspect} is set before the beat is refreshed. */
    void stalled(long gapMs) {
        epoch++;
        suspect = true;
        stalls.incrementAndGet();
        LOG.warn("This node did not run for {} ms: fenced until a majority confirms its membership", gapMs);
    }

    private void confirm() {
        if (!manager.getStatus().allowInvocations()) {
            return;
        }
        List<Address> view = manager.getMembers();
        Address self = manager.getAddress();
        if (view == null || view.size() < 2) {
            suspect = false;               // alone: the caches' partition handling decides
            return;
        }
        if (!confirming.compareAndSet(false, true)) {
            return;
        }
        long asked = epoch;
        AtomicInteger votes = new AtomicInteger(1);
        List<Address> others = view.stream().filter(a -> !a.equals(self)).toList();
        boolean sent = false;
        try {
            manager.executor().filterTargets(others).timeout(CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .submitConsumer(new IsMember(id(self)), (from, member, error) -> {
                        if (error == null && Boolean.TRUE.equals(member)) {
                            confirmed(votes.incrementAndGet(), view.size(), asked);
                        }
                    })
                    .whenComplete((ignored, error) -> confirming.set(false));
            sent = true;
        } finally {
            if (!sent) {
                confirming.set(false);
            }
        }
    }

    /** Called per answer: one silent member must not delay a majority that answered. */
    private void confirmed(int votes, int members, long asked) {
        if (suspect && votes * 2 > members && asked == epoch) {
            suspect = false;
            LOG.info("Membership confirmed by {} of {} members after a stall", votes, members);
        }
    }

    static String id(Address address) {
        return address instanceof JGroupsAddress jg && jg.getJGroupsAddress() instanceof UUID uuid
                ? uuid.toStringLong() : String.valueOf(address);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    /** Runs on the other members: is this incarnation in your view? */
    static final class IsMember implements Function<EmbeddedCacheManager, Boolean>, Serializable {
        private static final long serialVersionUID = 1L;
        private final String member;

        IsMember(String member) {
            this.member = member;
        }

        @Override
        public Boolean apply(EmbeddedCacheManager manager) {
            List<Address> view = manager.getMembers();
            return view != null && view.stream().anyMatch(a -> member.equals(id(a)));
        }
    }
}
