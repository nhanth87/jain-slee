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

import java.io.Serializable;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.remoting.transport.Address;

/**
 * systemd readiness and watchdog notifications backed by one bounded liveness probe.
 * A missed or slow check withholds the next ping; no probe runs on application threads.
 *
 * <p>Withholding pings for {@code WatchdogSec} makes systemd kill and restart the process.
 * The probe therefore asks "is this process stuck", never "is the cluster healthy": a
 * member that lost its quorum must keep pinging, or the restart costs its vote.
 *
 * <p>An application that runs under {@code Type=notify} starts one itself, after it is up:
 * <pre>ClusterWatchdog.systemd("ss7-1", ClusterWatchdog.all(
 *         ClusterWatchdog.clusterAlive(clusterManager), () -&gt; myRouterAnswers())).start();</pre>
 */
public final class ClusterWatchdog implements AutoCloseable {

    public static final String PROP_INTERVAL_MS = "microjainslee.watchdog.interval-ms";
    public static final String PROP_TIMEOUT_MS = "microjainslee.watchdog.timeout-ms";

    private static final Logger LOG = LogManager.getLogger(ClusterWatchdog.class);
    private static final long DEFAULT_INTERVAL_MS = 2_000L;
    private static final long DEFAULT_TIMEOUT_MS = 2_000L;

    @FunctionalInterface
    public interface LivenessCheck {
        void check() throws Exception;
    }

    interface Notifications extends AutoCloseable {
        boolean enabled();

        boolean ready();

        boolean watchdog();

        boolean stopping();

        @Override
        void close();
    }

    private final String name;
    private final Notifications notifications;
    private final long intervalMs;
    private final long timeoutMs;
    private final LivenessCheck check;
    private final Supplier<long[]> deadlockDetector;
    private final AtomicLong successfulProbes = new AtomicLong();
    private final AtomicLong failedProbes = new AtomicLong();

    private volatile String lastFailure;
    private ScheduledExecutorService scheduler;
    private ExecutorService probeExecutor;
    private Future<?> inFlight;
    private long probeStartedNanos;
    private boolean probeExpired;
    private boolean started;
    private boolean readySent;
    private boolean closed;

    public static ClusterWatchdog systemd(String name, LivenessCheck check) {
        return new ClusterWatchdog(name, SystemdNotify.fromEnvironment(),
                intervalMs(),
                positiveLong(PROP_TIMEOUT_MS, DEFAULT_TIMEOUT_MS), check,
                ClusterWatchdog::findDeadlockedThreads);
    }

    ClusterWatchdog(String name, Notifications notifications, long intervalMs, long timeoutMs,
            LivenessCheck check, Supplier<long[]> deadlockDetector) {
        this.name = Objects.requireNonNull(name, "name");
        this.notifications = Objects.requireNonNull(notifications, "notifications");
        if (intervalMs <= 0 || timeoutMs <= 0) {
            throw new IllegalArgumentException("watchdog intervals must be positive");
        }
        this.intervalMs = intervalMs;
        this.timeoutMs = timeoutMs;
        this.check = Objects.requireNonNull(check, "check");
        this.deadlockDetector = Objects.requireNonNull(deadlockDetector, "deadlockDetector");
    }

    /**
     * Run one successful probe before READY=1, then ping after every successful probe.
     * Without NOTIFY_SOCKET this is a no-op and creates no threads.
     */
    public synchronized void start() {
        if (started) {
            return;
        }
        if (closed) {
            throw new IllegalStateException("watchdog is closed");
        }
        started = true;
        if (!notifications.enabled()) {
            return;
        }
        probeExecutor = Executors.newSingleThreadExecutor(r -> daemon(r, name + "-liveness"));
        startProbe();
        try {
            awaitInitialProbe();
        } catch (RuntimeException e) {
            close();
            throw e;
        }
        if (!notifications.ready()) {
            close();
            throw new IllegalStateException("READY=1 could not be sent");
        }
        readySent = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, name + "-watchdog"));
        scheduler.scheduleWithFixedDelay(this::tickSafely, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void awaitInitialProbe() {
        try {
            inFlight.get(timeoutMs, TimeUnit.MILLISECONDS);
            successfulProbes.incrementAndGet();
            inFlight = null;
        } catch (TimeoutException e) {
            probeExpired = true;
            recordFailure("initial liveness probe exceeded " + timeoutMs + " ms");
            throw new IllegalStateException(lastFailure, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            recordFailure("initial liveness probe interrupted");
            throw new IllegalStateException(lastFailure, e);
        } catch (ExecutionException | CancellationException e) {
            recordFailure("initial liveness probe failed: " + failureOf(e));
            throw new IllegalStateException(lastFailure, e);
        }
    }

    private void tickSafely() {
        try {
            synchronized (this) {
                if (closed) {
                    return;
                }
                tick();
            }
        } catch (RuntimeException e) {
            LOG.warn("[{}] watchdog tick failed: {}", name, e.toString());
        }
    }

    private void tick() {
        if (inFlight == null) {
            startProbe();
        }
        if (inFlight.isDone()) {
            boolean wasExpired = probeExpired;
            try {
                inFlight.get(0, TimeUnit.NANOSECONDS);
                if (!wasExpired) {
                    successfulProbes.incrementAndGet();
                    lastFailure = null;
                    notifications.watchdog();
                }
            } catch (ExecutionException | CancellationException e) {
                if (!wasExpired) {
                    recordFailure("liveness probe failed: " + failureOf(e));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                recordFailure("watchdog interrupted while reading a completed probe");
            } catch (TimeoutException e) {
                recordFailure("completed liveness probe was not readable");
            } finally {
                inFlight = null;
            }
            return;
        }
        if (!probeExpired && System.nanoTime() - probeStartedNanos >= TimeUnit.MILLISECONDS.toNanos(timeoutMs)) {
            probeExpired = true;
            recordFailure("liveness probe exceeded " + timeoutMs + " ms; ping withheld");
        }
    }

    private void startProbe() {
        probeStartedNanos = System.nanoTime();
        probeExpired = false;
        inFlight = probeExecutor.submit(() -> {
            long[] deadlocked = deadlockDetector.get();
            if (deadlocked != null && deadlocked.length > 0) {
                throw new IllegalStateException("JVM deadlock detected, thread count=" + deadlocked.length);
            }
            check.check();
            return null;
        });
    }

    private void recordFailure(String failure) {
        lastFailure = failure;
        failedProbes.incrementAndGet();
        LOG.warn("[{}] {}", name, failure);
    }

    private static String failureOf(Throwable failure) {
        Throwable cause = failure instanceof ExecutionException && failure.getCause() != null
                ? failure.getCause() : failure;
        return cause.toString();
    }

    /** Every check in order, within the one probe timeout. */
    public static LivenessCheck all(LivenessCheck... checks) {
        LivenessCheck[] copy = checks.clone();
        return () -> {
            for (LivenessCheck check : copy) {
                check.check();
            }
        };
    }

    /**
     * The cache manager runs, its JGroups channel is connected, and a task handed to this
     * member's own executor comes back. Local only, and true in a minority partition.
     */
    public static LivenessCheck clusterAlive(ClusterManager cluster) {
        return () -> {
            EmbeddedCacheManager manager = cluster.getCacheManager();
            if (!manager.getStatus().allowInvocations()) {
                throw new IllegalStateException("cache manager is " + manager.getStatus());
            }
            if (!cluster.isClusterMode()) {
                return;
            }
            if (!cluster.isChannelConnected()) {
                throw new IllegalStateException("JGroups channel is not connected");
            }
            Address self = manager.getAddress();
            manager.executor().filterTargets(List.of(self)).submitConsumer(new Echo(), (from, value, error) -> {
                if (error != null) {
                    throw new IllegalStateException("local cluster task failed", error);
                }
            }).get(DEFAULT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        };
    }

    private static final class Echo implements Function<EmbeddedCacheManager, Boolean>, Serializable {
        private static final long serialVersionUID = 1L;

        @Override
        public Boolean apply(EmbeddedCacheManager manager) {
            return Boolean.TRUE;
        }
    }

    /** Ping at least four times per WatchdogSec when systemd told us what that is. */
    private static long intervalMs() {
        long configured = positiveLong(PROP_INTERVAL_MS, DEFAULT_INTERVAL_MS);
        String usec = System.getenv("WATCHDOG_USEC");
        if (usec == null || usec.isBlank()) {
            return configured;
        }
        return Math.max(50, Math.min(configured, Long.parseLong(usec.trim()) / 4_000));
    }

    private static long positiveLong(String property, long defaultValue) {
        long value = Long.getLong(property, defaultValue);
        if (value <= 0) {
            throw new IllegalArgumentException(property + " must be positive");
        }
        return value;
    }

    private static Thread daemon(Runnable task, String threadName) {
        Thread thread = new Thread(task, threadName);
        thread.setDaemon(true);
        return thread;
    }

    static long[] findDeadlockedThreads() {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        return threads.findDeadlockedThreads();
    }

    public boolean isEnabled() {
        return notifications.enabled();
    }

    public long successfulProbes() {
        return successfulProbes.get();
    }

    public long failedProbes() {
        return failedProbes.get();
    }

    public String lastFailure() {
        return lastFailure;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        if (probeExecutor != null) {
            probeExecutor.shutdownNow();
        }
        if (readySent) {
            notifications.stopping();
        }
        notifications.close();
    }
}
