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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Replicates per-key state behind the threads that change it (ADR 0007, async
 * consistency model).
 *
 * <p>The thread handling a dialog only marks its key {@link #dirty}; one virtual thread
 * reads the state, serializes it and issues the cache writes. What that buys:
 * <ul>
 *   <li><b>The hot path does no replication work.</b> An {@code *Async} cache write still
 *       runs the interceptor chain and marshals the value on the calling thread; here
 *       the caller's cost is one map update.</li>
 *   <li><b>Changes coalesce.</b> A key marked dirty several times before its turn is
 *       written once, with its newest state.</li>
 *   <li><b>Short-lived keys cost nothing.</b> A key {@link #closed} before its first
 *       write is never written and never removed.</li>
 * </ul>
 *
 * <p>The price is the write-behind window: a node that dies loses the state of the
 * last {@code delay} (plus whatever the lane had queued). That state is the same one a
 * crash already loses for a dialog whose message was in flight; the peer (or the
 * application) retries it.
 *
 * <p>Writes and the removal of one key are issued in order, from the lane's thread.
 *
 * @param <T> what the writer reports as written for a key: it gets it back on the next
 *            write (to send only what changed) and on removal (to know what to delete)
 */
public final class WriteBehindLane<T> implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger(WriteBehindLane.class);

    /** Reads a key's current state and replicates it. Called on the lane's thread only. */
    public interface Writer<T> {

        /**
         * @param written what the previous call returned for this key; {@code null} on
         *                the first write
         * @return what is now replicated for the key; {@code null} when nothing is (the
         *         key's state is already gone) — the lane then issues no removal for it
         */
        T write(String key, T written);

        /** The key closed after {@code written} was replicated: delete it. */
        void remove(String key, T written);
    }

    private static final class Entry<T> {
        final String key;
        long dueNanos;
        boolean open = true;
        boolean dirty;
        boolean queued;
        T written;

        Entry(String key) {
            this.key = key;
        }
    }

    private enum Action { NONE, WRITE, REMOVE }

    private final String name;
    private final long delayNanos;
    private final Writer<T> writer;
    private final ConcurrentHashMap<String, Entry<T>> entries = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Entry<T>> queue = new ConcurrentLinkedQueue<>();
    private final LongAdder writes = new LongAdder();
    private final LongAdder removals = new LongAdder();
    private final LongAdder neverWritten = new LongAdder();
    private final LongAdder coalesced = new LongAdder();
    private final Thread thread;
    private volatile boolean running = true;
    private volatile boolean idle;

    /**
     * @param delayMs how long a change waits before it is written; {@code 0} writes as
     *                soon as the lane gets to it
     */
    public WriteBehindLane(String name, long delayMs, Writer<T> writer) {
        this.name = Objects.requireNonNull(name, "name");
        this.writer = Objects.requireNonNull(writer, "writer");
        if (delayMs < 0) {
            throw new IllegalArgumentException("delayMs must be >= 0: " + delayMs);
        }
        this.delayNanos = TimeUnit.MILLISECONDS.toNanos(delayMs);
        this.thread = Thread.ofVirtual().name("write-behind-" + name).start(this::run);
    }

    /** The key's state changed: write it after the delay. */
    public void dirty(String key) {
        if (key == null || !running) {
            return;
        }
        entries.compute(key, (k, existing) -> {
            Entry<T> e = existing != null ? existing : new Entry<>(k);
            e.open = true;
            if (e.dirty) {
                coalesced.increment();
            }
            e.dirty = true;
            enqueue(e, delayNanos);
            return e;
        });
        wake();
    }

    /**
     * The key's state is already in the cluster, written by another node and taken over
     * here: it is removed when the key closes, even if this node never writes it.
     */
    public void adopt(String key, T written) {
        if (key == null || written == null || !running) {
            return;
        }
        entries.compute(key, (k, existing) -> {
            Entry<T> e = existing != null ? existing : new Entry<>(k);
            e.open = true;
            if (e.written == null) {
                e.written = written;
            }
            return e;
        });
    }

    /** The key ended: remove what was written for it — nothing, when it never was. */
    public void closed(String key) {
        if (key == null) {
            return;
        }
        entries.computeIfPresent(key, (k, e) -> {
            e.open = false;
            e.dirty = false;
            if (e.written == null) {
                neverWritten.increment();
                return null;                  // a queued write finds the entry gone and skips
            }
            enqueue(e, 0L);
            return e;
        });
        wake();
    }

    private void enqueue(Entry<T> e, long afterNanos) {
        if (!e.queued) {
            e.queued = true;
            e.dueNanos = System.nanoTime() + afterNanos;
            queue.add(e);
        }
    }

    private void wake() {
        if (idle) {
            LockSupport.unpark(thread);
        }
    }

    private void run() {
        while (running) {
            Entry<T> head = queue.peek();
            if (head == null) {
                idle = true;
                if (queue.peek() == null && running) {
                    LockSupport.park(this);
                }
                idle = false;
                continue;
            }
            long wait = head.dueNanos - System.nanoTime();
            if (wait > 0) {
                LockSupport.parkNanos(this, wait);
                continue;
            }
            queue.poll();
            process(head);
        }
    }

    private void process(Entry<T> e) {
        Action[] action = {Action.NONE};
        Object[] written = new Object[1];
        entries.compute(e.key, (k, current) -> {
            if (current != e) {
                return current;               // closed before its turn, or replaced by a newer entry
            }
            e.queued = false;
            written[0] = e.written;
            if (e.open) {
                if (e.dirty) {
                    e.dirty = false;
                    action[0] = Action.WRITE;
                }
                return e;
            }
            if (e.written != null) {
                action[0] = Action.REMOVE;
            }
            return null;
        });
        @SuppressWarnings("unchecked")
        T previous = (T) written[0];
        try {
            switch (action[0]) {
                case WRITE -> write(e, previous);
                case REMOVE -> {
                    writer.remove(e.key, previous);
                    removals.increment();
                }
                case NONE -> { }
            }
        } catch (RuntimeException failure) {
            LOG.warn("[{}] write-behind of {} failed: {}", name, e.key, failure.toString());
        }
    }

    private void write(Entry<T> e, T previous) {
        T now = writer.write(e.key, previous);
        if (now != null) {
            writes.increment();
        }
        boolean[] closedMeanwhile = {false};
        entries.compute(e.key, (k, current) -> {
            if (current == e) {
                e.written = now;
            } else {
                closedMeanwhile[0] = true;    // closed while the write ran: it saw written == null
            }
            return current;
        });
        if (closedMeanwhile[0] && now != null) {
            writer.remove(e.key, now);
            removals.increment();
        }
    }

    /** Keys currently tracked (open, or closed and waiting for their removal). */
    public int tracked() {
        return entries.size();
    }

    /** Entries waiting for their turn. */
    public int backlog() {
        return queue.size();
    }

    /** Writes issued. */
    public long writes() {
        return writes.sum();
    }

    /** Removals issued. */
    public long removals() {
        return removals.sum();
    }

    /** Keys that closed before they were ever written. */
    public long neverWritten() {
        return neverWritten.sum();
    }

    /** Changes folded into a write that was already pending. */
    public long coalesced() {
        return coalesced.sum();
    }

    /** Stop the lane. Pending writes are dropped: the node is leaving. */
    @Override
    public void close() {
        running = false;
        LockSupport.unpark(thread);
        entries.clear();
        queue.clear();
    }

    @Override
    public String toString() {
        return "WriteBehindLane[" + name + ", delayMs=" + TimeUnit.NANOSECONDS.toMillis(delayNanos)
                + ", tracked=" + entries.size() + ", backlog=" + queue.size() + "]";
    }
}
