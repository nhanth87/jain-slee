/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.api;

import java.util.Collection;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Profile rows shared by every node of a cluster.
 *
 * <p>Without one, each node has its own Profiles: a balance changed on node A is unknown to
 * node B. With one installed ({@code MicroSleeContainer.installSharedProfileStore}), the
 * Profile Facility keeps its in-memory tables as a local copy of these rows. SBB code does
 * not change: reads stay in memory, field writes are replicated in the background, and
 * create, remove, {@code addToLong}, {@code updateField} and {@code compareAndSetField} are
 * atomic across the cluster.
 *
 * <p>This is not a {@link DurableProfileStore}, which one node writes its rows <em>behind</em>
 * and reads back after a restart. Both can be installed together.
 *
 * <p>{@link #create}, {@link #update}, {@link #seed} and {@link #remove} may wait for the
 * network; every other method answers from local memory. All of them are thread-safe.
 */
public interface SharedProfileStore extends AutoCloseable {

    /**
     * One row as the cluster knows it.
     *
     * @param fields the fields, unmodifiable
     * @param stamp  grows with every change of the row
     */
    record Row(Map<String, Object> fields, long stamp) {
    }

    /** Whether the rows of this table are shared; the others stay local to each node. */
    boolean isShared(String tableName);

    /** {@code false} while this node must not change shared rows, e.g. cut off from the majority. */
    boolean isWritable();

    /** Identifies the current run of the cluster: changes only after every node was down. */
    String epoch();

    /**
     * Reports every row that changed, whichever node changed it, once the local copy
     * ({@link #get}) shows the change. The listener must not block nor call back into a
     * method that waits for the network.
     *
     * @param changed called per changed row; {@code null} stops all reports
     * @param resync  called when any row may have changed without a report, e.g. after a split
     *                network was repaired: compare everything
     */
    void onChange(Consumer<ProfileID> changed, Runnable resync);

    /** @return the row, or {@code null} when it does not exist */
    Row get(ProfileID id);

    /** Names of the rows of a table. */
    Collection<String> names(String tableName);

    /** @return {@code false} when the row exists already, on any node */
    boolean create(ProfileID id, Map<String, Object> fields);

    /**
     * Change a row atomically.
     *
     * @param change edits the given map and returns {@code true}, or returns {@code false} to
     *               leave the row alone. It runs again when another node changed the row
     *               meanwhile, so it must not have other effects
     * @return the row afterwards, or {@code null} when it does not exist
     */
    Row update(ProfileID id, Predicate<Map<String, Object>> change);

    /** Put back a row saved earlier, unless the cluster holds a newer one. */
    void seed(ProfileID id, Row saved);

    void remove(ProfileID id);

    /** Stop following the cluster. Does not stop the cluster itself. */
    @Override
    void close();
}
