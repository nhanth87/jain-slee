/*
 * micro-jainslee 1.2.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.core;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The event types at least one SBB can receive: the union of every event mask the
 * container has seen — the default mask of each registered SBB type and the mask of each
 * entity, including masks changed at run time.
 *
 * <p>It only grows. An event type that is not in it cannot be delivered to anybody,
 * whatever gets attached to its activity later, so a resource adaptor may skip firing it
 * ({@link com.microjainslee.api.RaBootstrapPort#hasReceiver}). An accept-all mask
 * anywhere makes every type receivable.
 */
final class EventInterest {

    private final Set<Class<?>> accepted = ConcurrentHashMap.newKeySet();
    private volatile boolean all;

    /** Record a mask in use. {@code null} is the accept-all default. */
    void add(EventMask mask) {
        if (all) {
            return;
        }
        if (mask == null || mask.isAcceptAll()) {
            all = true;
            return;
        }
        if (mask.isEmpty()) {
            return;
        }
        for (Class<?> type : mask.rawAccepted()) {
            if (!accepted.contains(type)) {
                accepted.add(type);
            }
        }
    }

    /** An SBB object the container cannot read a mask from: it gets every event. */
    void addUnknownReceiver() {
        all = true;
    }

    boolean accepts(Class<?> eventType) {
        return all || accepted.contains(eventType);
    }
}
