/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.microjainslee.api.Profile;
import com.microjainslee.api.ProfileFieldTypes;
import com.microjainslee.api.ProfileID;
import com.microjainslee.api.SharedProfileStore;

/**
 * Keeps the in-memory profile tables equal to the rows of a {@link SharedProfileStore}.
 *
 * <p>A table row is always <em>the shared row plus this node's own writes that are not
 * replicated yet</em>. A field write is visible on this node at once, is released when its
 * event delivery commits and reaches the other nodes a few milliseconds later, so an SBB
 * never waits for the network to set a field. Only the fields that were written travel: two
 * nodes writing different fields of one row both keep their change. Operations whose result
 * depends on the other nodes (create, remove, atomic updates) wait for the cluster.
 *
 * <p>Locks: {@code senders} serializes the cluster operations of a row and is held while
 * waiting for the network; {@code rows} protects the row and its pending writes and never
 * is, because the thread reporting remote changes takes it. Order: sender, then row.
 */
final class SharedProfiles implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger(SharedProfiles.class);

    /** How long writes of a row are collected before they are replicated. */
    static final String PROP_WINDOW_MS = "microjainslee.profile.replication-window-ms";

    static final Object KEEP = new Object();

    private static final int STRIPES = 256;
    private static final int MAX_CONCURRENT_SENDS = 256;
    private static final long RETRY_MS = 500;

    /** One uncommitted or not yet replicated write; {@code tx == null} once committed. */
    private static final class Write {
        final Object value;
        SbbTransactionContext tx;

        Write(Object value, SbbTransactionContext tx) {
            this.value = value;
            this.tx = tx;
        }
    }

    private final SharedProfileStore store;
    private final Map<String, InMemoryProfileTable> tables;
    private final Function<ProfileID, Profile> newRow;
    private final Consumer<ProfileID> onApplied;
    /** Row → field → writes, oldest first. Guarded by the row's lock. */
    private final ConcurrentHashMap<ProfileID, Map<String, List<Write>>> pending = new ConcurrentHashMap<>();
    /** Rows with committed writes to replicate. */
    private final Set<ProfileID> outbox = ConcurrentHashMap.newKeySet();
    private final ReentrantLock[] rows = locks();
    private final ReentrantLock[] senders = locks();
    private final Semaphore wake = new Semaphore(0);
    private final LongAdder dropped = new LongAdder();
    private final long windowMs = Long.getLong(PROP_WINDOW_MS, 5);
    private final Thread replicator;
    private volatile boolean closed;

    SharedProfiles(SharedProfileStore store, Map<String, InMemoryProfileTable> tables,
            Function<ProfileID, Profile> newRow, Consumer<ProfileID> onApplied) {
        this.store = store;
        this.tables = tables;
        this.newRow = newRow;
        this.onApplied = onApplied;
        store.onChange(this::refresh, () -> Thread.ofVirtual().name("profile-resync").start(this::resync));
        this.replicator = Thread.ofVirtual().name("profile-replicator").start(this::replicate);
    }

    private static ReentrantLock[] locks() {
        ReentrantLock[] locks = new ReentrantLock[STRIPES];
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private static ReentrantLock lock(ReentrantLock[] locks, ProfileID id) {
        int h = id.hashCode();
        return locks[(h ^ (h >>> 16)) & (STRIPES - 1)];
    }

    boolean covers(String tableName) {
        return store.isShared(tableName);
    }

    SharedProfileStore store() {
        return store;
    }

    /** Writes given up because this node was cut off, or because the row was gone. */
    long droppedWrites() {
        return dropped.sum();
    }

    // ------------------------------------------------------------------ whole rows and tables

    /** Publish the rows this node has of the table, then take over everything the cluster has. */
    void attach(InMemoryProfileTable table) {
        String name = table.getProfileTableName();
        for (String row : table.snapshotProfiles().keySet()) {
            ProfileID id = new ProfileID(name, row);
            Map<String, Object> fields = table.snapshotFields(row);
            if (fields != null && store.get(id) == null) {
                create(id, fields);
            }
        }
        for (String row : store.names(name)) {
            refresh(new ProfileID(name, row));
        }
    }

    private void resync() {
        try {
            compareAll();
        } catch (RuntimeException e) {
            if (!closed) {
                // The next change of the cluster compares again.
                LOG.warn("Profiles could not be compared with the cluster: {}", e.toString());
            }
        }
    }

    private void compareAll() {
        for (InMemoryProfileTable table : tables.values()) {
            String name = table.getProfileTableName();
            if (covers(name)) {
                Set<String> all = new HashSet<>(store.names(name));
                all.addAll(table.snapshotProfiles().keySet());
                all.forEach(row -> refresh(new ProfileID(name, row)));
            }
        }
    }

    boolean create(ProfileID id, Map<String, Object> fields) {
        requireWritable(id);
        boolean created = store.create(id, fields);
        refresh(id);
        return created;
    }

    void remove(ProfileID id) {
        requireWritable(id);
        ReentrantLock sender = lock(senders, id);
        sender.lock();
        try {
            store.remove(id);
        } finally {
            sender.unlock();
        }
        refresh(id);
    }

    void removeAll(String tableName) {
        for (String row : new ArrayList<>(store.names(tableName))) {
            remove(new ProfileID(tableName, row));
        }
    }

    // ------------------------------------------------------------------ field writes

    void write(InMemoryProfileTable table, ProfileID id, String field, Object value, SbbTransactionContext tx) {
        requireWritable(id);
        ReentrantLock row = lock(rows, id);
        row.lock();
        try {
            table.writeField(id.getProfileName(), field, value);      // refuses a bad type or a missing row
            List<Write> writes = pending.computeIfAbsent(id, k -> new HashMap<>())
                    .computeIfAbsent(field, k -> new ArrayList<>(1));
            // A later write of the same owner replaces its earlier one.
            if (!writes.isEmpty() && writes.getLast().tx == tx) {
                writes.removeLast();
            }
            writes.add(new Write(value, tx));
        } finally {
            row.unlock();
        }
        if (tx == null) {
            outbox.add(id);
            wake.release();
        } else {
            tx.onEnd(id, committed -> end(id, tx, committed));
        }
    }

    private void end(ProfileID id, SbbTransactionContext tx, boolean committed) {
        ReentrantLock row = lock(rows, id);
        row.lock();
        try {
            Map<String, List<Write>> fields = pending.get(id);
            if (fields == null) {
                return;
            }
            for (List<Write> writes : fields.values()) {
                if (committed) {
                    writes.forEach(w -> w.tx = w.tx == tx ? null : w.tx);
                } else {
                    writes.removeIf(w -> w.tx == tx);
                }
            }
            prune(id, fields);
        } finally {
            row.unlock();
        }
        if (committed) {
            outbox.add(id);
            wake.release();
        } else {
            refresh(id);
        }
    }

    // ------------------------------------------------------------------ atomic updates

    /**
     * Replace a field by {@code fn(current)} on the whole cluster. Own writes of the row that
     * are still pending go first, in the same step. {@code fn} returns {@link #KEEP} to leave
     * the field alone; it may run more than once.
     *
     * @return {@code false} when the row does not exist
     */
    boolean update(ProfileID id, String field, UnaryOperator<Object> fn) {
        requireWritable(id);
        SbbTransactionContext tx = activeTransaction();
        return send(id, field, tx, fields -> {
            Object next = fn.apply(fields.get(field));
            if (next == KEEP) {
                return false;
            }
            ProfileFieldTypes.assertAllowed(field, next);
            put(fields, field, next);
            return true;
        });
    }

    static SbbTransactionContext activeTransaction() {
        SbbTransactionContext tx = ActivityContextTransactionRegistry.current();
        return tx != null && tx.isActive() ? tx : null;
    }

    /**
     * One cluster operation: the committed writes of the row, plus {@code tx}'s own writes of
     * {@code atomicField}, then {@code change}.
     */
    private boolean send(ProfileID id, String atomicField, SbbTransactionContext tx,
            Predicate<Map<String, Object>> change) {
        ReentrantLock sender = lock(senders, id);
        sender.lock();
        try {
            Map<String, Write> sent = sendable(id, atomicField, tx);
            if (sent.isEmpty() && change == null) {
                return true;
            }
            SharedProfileStore.Row result = store.update(id, fields -> {
                boolean changed = false;
                for (Map.Entry<String, Write> w : sent.entrySet()) {
                    changed |= put(fields, w.getKey(), w.getValue().value);
                }
                return (change != null && change.test(fields)) | changed;
            });
            if (result == null) {
                dropped.add(sent.size());       // removed by another node: nothing left to write to
            }
            settle(id, sent);
            return result != null;
        } finally {
            sender.unlock();
        }
    }

    private Map<String, Write> sendable(ProfileID id, String atomicField, SbbTransactionContext tx) {
        Map<String, Write> out = new HashMap<>();
        ReentrantLock row = lock(rows, id);
        row.lock();
        try {
            Map<String, List<Write>> fields = pending.get(id);
            if (fields != null) {
                fields.forEach((field, writes) -> {
                    for (Write w : writes) {
                        if (w.tx == null || (w.tx == tx && field.equals(atomicField))) {
                            out.put(field, w);      // the newest one wins
                        }
                    }
                });
            }
        } finally {
            row.unlock();
        }
        return out;
    }

    /** The writes reached the cluster (or were given up): they are not pending any more. */
    private void settle(ProfileID id, Map<String, Write> sent) {
        ReentrantLock row = lock(rows, id);
        row.lock();
        try {
            Map<String, List<Write>> fields = pending.get(id);
            if (fields != null) {
                sent.forEach((field, last) -> {
                    List<Write> writes = fields.get(field);
                    int at = writes == null ? -1 : writes.indexOf(last);
                    for (int i = at; i >= 0; i--) {
                        if (i == at || writes.get(i).tx == null) {
                            writes.remove(i);
                        }
                    }
                });
                prune(id, fields);
            }
        } finally {
            row.unlock();
        }
        refresh(id);
    }

    private void prune(ProfileID id, Map<String, List<Write>> fields) {
        fields.values().removeIf(List::isEmpty);
        if (fields.isEmpty()) {
            pending.remove(id);
        }
    }

    // ------------------------------------------------------------------ cluster → table

    /** Make the table row equal to the shared row plus the pending writes of this node. */
    void refresh(ProfileID id) {
        InMemoryProfileTable table = tables.get(id.getProfileTableName());
        if (table == null) {
            return;         // not created on this node yet: attach() will load it
        }
        boolean changed;
        ReentrantLock row = lock(rows, id);
        row.lock();
        try {
            SharedProfileStore.Row shared = store.get(id);
            if (shared == null) {
                pending.remove(id);
                changed = table.remove(id.getProfileName()) != null;
            } else {
                Map<String, Object> fields = new HashMap<>(shared.fields());
                Map<String, List<Write>> own = pending.get(id);
                if (own != null) {
                    own.forEach((field, writes) -> put(fields, field, writes.getLast().value));
                }
                changed = table.apply(id.getProfileName(), fields, () -> newRow.apply(id));
            }
        } finally {
            row.unlock();
        }
        if (changed) {
            onApplied.accept(id);
        }
    }

    /** @return whether the map changed */
    private static boolean put(Map<String, Object> fields, String field, Object value) {
        Object old = value == null ? fields.remove(field) : fields.put(field, value);
        return !Objects.deepEquals(old, value);
    }

    // ------------------------------------------------------------------ replication

    private void replicate() {
        while (!closed) {
            try {
                wake.acquire();
                Thread.sleep(windowMs);
                wake.drainPermits();
                if (!flush()) {
                    Thread.sleep(RETRY_MS);
                    wake.release();
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                LOG.error("Profile replication cycle failed", e);
            }
        }
    }

    /**
     * Replicate every committed write now.
     *
     * @return {@code false} when some rows could not be replicated; they stay queued
     */
    boolean flush() {
        List<ProfileID> batch = new ArrayList<>(outbox);
        if (batch.isEmpty()) {
            return true;
        }
        Set<ProfileID> failed = ConcurrentHashMap.newKeySet();
        if (batch.size() == 1) {
            flush(batch.getFirst(), failed);
        } else {
            Semaphore slots = new Semaphore(MAX_CONCURRENT_SENDS);
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                for (ProfileID id : batch) {
                    slots.acquireUninterruptibly();
                    threads.execute(() -> {
                        try {
                            flush(id, failed);
                        } finally {
                            slots.release();
                        }
                    });
                }
            }
        }
        if (!failed.isEmpty()) {
            LOG.warn("{} profile rows are not replicated yet, e.g. {}", failed.size(), failed.iterator().next());
        }
        return failed.isEmpty();
    }

    private void flush(ProfileID id, Set<ProfileID> failed) {
        outbox.remove(id);
        try {
            if (store.isWritable()) {
                send(id, null, null, null);
                return;
            }
            // Cut off: the majority goes on without these writes. Sending them after the
            // repair would overwrite newer values.
            Map<String, Write> lost = sendable(id, null, null);
            if (!lost.isEmpty()) {
                dropped.add(lost.size());
                LOG.error("This node is cut off from the cluster: writes of profile {} are lost: {}",
                        id, lost.keySet());
                settle(id, lost);
            }
        } catch (RuntimeException e) {
            LOG.debug("Profile {} not replicated: {}", id, e.toString());
            outbox.add(id);
            failed.add(id);
        }
    }

    private void requireWritable(ProfileID id) {
        if (!store.isWritable()) {
            throw new IllegalStateException("Profile " + id + " cannot be changed: this node is cut off "
                    + "from the majority of the cluster");
        }
    }

    @Override
    public void close() {
        closed = true;
        replicator.interrupt();
        try {
            replicator.join(TimeUnit.SECONDS.toMillis(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!flush()) {
            LOG.error("{} profile rows were not replicated before shutdown", new HashSet<>(outbox).size());
        }
        store.onChange(null, null);
        store.close();
    }
}
