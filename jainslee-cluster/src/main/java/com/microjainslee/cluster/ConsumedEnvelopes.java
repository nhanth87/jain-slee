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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Envelope ids a sticky mailbox has already consumed, newest {@code capacity} of them.
 *
 * <p>Infinispan may fire {@code @CacheEntryCreated} on a clustered listener more than once
 * for one write: a write retried across a topology change (a member starting the cache,
 * joining or leaving) notifies again. The mailbox removes an envelope only after delivering
 * it (at-least-once across a crash), so the duplicate notification found nothing telling it
 * the envelope was done and delivered it a second time (ActiveActiveTwoNodeLabTest:
 * the owner consumed one envelope twice). Envelope ids are random UUIDs, one per
 * envelope, and a duplicate arrives within milliseconds, so a bounded window is enough.
 *
 * <p>Not thread-safe: owned by the mailbox's single draining thread.
 */
final class ConsumedEnvelopes {

    private final Map<String, Boolean> recent;

    ConsumedEnvelopes(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1, was " + capacity);
        }
        this.recent = new LinkedHashMap<>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > capacity;
            }
        };
    }

    /** {@code true} the first time {@code envelopeId} is seen; {@code false} for a repeat. */
    boolean firstDelivery(String envelopeId) {
        return recent.put(envelopeId, Boolean.TRUE) == null;
    }
}
