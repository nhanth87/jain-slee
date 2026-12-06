/*
 * micro-jainslee — example application (example-ss7-cluster-lab)
 */

package com.example.ss7clusterlab;

import java.util.concurrent.atomic.AtomicLong;

/** Per-node dialog counters, read once a second by the reporter. */
public final class LabStats {

    /** MO ProcessUnstructuredSS-Request received (TC-BEGIN). */
    final AtomicLong begins = new AtomicLong();
    /** Final ProcessUnstructuredSS-Response sent (TC-END) — one per completed dialog. */
    final AtomicLong completed = new AtomicLong();
    /** Commands the RA refused or failed to send. */
    final AtomicLong failures = new AtomicLong();
    /** Every event delivered to the SBB, by type (MAP message type for service events). */
    final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> delivered =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Time spent in {@code sendCommand} (the RA's synchronous send path), nanoseconds. */
    final java.util.concurrent.atomic.LongAdder sendNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder sends = new java.util.concurrent.atomic.LongAdder();

    void delivered(String type) {
        delivered.computeIfAbsent(type, k -> new java.util.concurrent.atomic.LongAdder()).increment();
    }
}
