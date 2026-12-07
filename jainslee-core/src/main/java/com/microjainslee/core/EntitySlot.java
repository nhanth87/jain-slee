/*
 * micro-jainslee 1.1.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.core;

import com.microjainslee.api.Sbb;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Reusable virtual-thread event loop shell. The VT is spawned once and
 * rebound to new SBB instances across session lifecycles.
 */
final class EntitySlot {

    private static final Runnable POISON = new Runnable() {
        @Override public void run() { /* signal exit only */ }
    };

    private static final AtomicLong SLOT_SEQUENCE = new AtomicLong();

    /** Set on every entity event-loop thread. */
    private static final ThreadLocal<Boolean> ON_ENTITY_THREAD = new ThreadLocal<>();

    /** True when the caller runs inside some SBB entity's event loop (e.g. in onEvent). */
    static boolean onEntityThread() {
        return ON_ENTITY_THREAD.get() != null;
    }

    private final long slotId = SLOT_SEQUENCE.incrementAndGet();
    private final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<Runnable>();
    private final AtomicBoolean parked = new AtomicBoolean(true);
    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private final Future<?> loopFuture;
    /**
     * Tasks accepted by any slot of the pool and not finished yet: queued, or running. The
     * slot keeps it, not the router, because only the slot knows about the tasks it drops
     * ({@link #unbind()}); a count kept by the submitter would creep up with every one.
     */
    private final LongAdder pending;

    private volatile String externalId;
    private volatile long entityId;
    private volatile Sbb boundSbb;
    /** The virtual thread running {@link EventLoop} (spawned once, reused across bindings). */
    private volatile Thread loopThread;

    /** A slot outside a pool counts its pending tasks for itself. */
    EntitySlot(ExecutorService owner) {
        this(owner, new LongAdder());
    }

    EntitySlot(ExecutorService owner, LongAdder pending) {
        this.pending = pending;
        this.loopFuture = owner.submit(new EventLoop());
    }

    long getSlotId() {
        return slotId;
    }

    String getExternalId() {
        return externalId;
    }

    long getEntityId() {
        return entityId;
    }

    Sbb getBoundSbb() {
        return boundSbb;
    }

    boolean isBound() {
        return externalId != null;
    }

    boolean isParked() {
        return parked.get();
    }

    boolean isShutdown() {
        return shutdown.get();
    }

    /** True when called from inside this slot's own event loop (e.g. from {@code onEvent}). */
    boolean isCurrentThread() {
        return loopThread == Thread.currentThread();
    }

    Future<?> getLoopFuture() {
        return loopFuture;
    }

    BlockingQueue<Runnable> getQueue() {
        return queue;
    }

    void bind(String externalId, long entityId, Sbb sbb) {
        if (externalId == null || sbb == null) {
            throw new IllegalArgumentException("externalId and sbb are required");
        }
        this.externalId = externalId;
        this.entityId = entityId;
        this.boundSbb = sbb;
    }

    void unbind() {
        this.externalId = null;
        this.entityId = 0L;
        this.boundSbb = null;
        int dropped = 0;
        Runnable task;
        while ((task = queue.poll()) != null) {
            if (task != POISON) {
                dropped++;
            }
        }
        pending.add(-dropped);
        parked.set(true);
    }

    void submit(Runnable task) {
        if (shutdown.get()) {
            throw new IllegalStateException("Entity slot shut down: " + slotId);
        }
        if (!isBound()) {
            throw new IllegalStateException("Entity slot is not bound: " + slotId);
        }
        pending.increment();
        queue.offer(task);
    }

    void markShutdown() {
        shutdown.set(true);
        queue.offer(POISON);
    }

    private final class EventLoop implements Runnable {
        @Override
        public void run() {
            loopThread = Thread.currentThread();
            ON_ENTITY_THREAD.set(Boolean.TRUE);
            try {
                while (!shutdown.get()) {
                    Runnable task = queue.poll();
                    if (task == null) {
                        // Idle: block until work or POISON arrives. Polling with a timeout here
                        // woke every idle slot 20x/s and burned CPU proportional to pool size.
                        parked.set(true);
                        try {
                            task = queue.take();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (task == POISON) {
                        return;
                    }
                    parked.set(false);
                    try {
                        task.run();
                    } catch (Throwable t) {
                        Sbb sbb = boundSbb;
                        if (sbb != null) {
                            try {
                                sbb.sbbExceptionThrown(
                                        t instanceof Exception ? (Exception) t : new RuntimeException(t),
                                        null, null);
                            } catch (Throwable ignored) {
                                // never let an exception escape the loop
                            }
                        }
                    } finally {
                        pending.decrement();
                    }
                }
            } finally {
                Runnable remaining;
                while ((remaining = queue.poll()) != null) {
                    if (remaining == POISON) {
                        continue;
                    }
                    try {
                        remaining.run();
                    } catch (Throwable ignored) {
                        // swallow
                    } finally {
                        pending.decrement();
                    }
                }
            }
        }
    }
}
