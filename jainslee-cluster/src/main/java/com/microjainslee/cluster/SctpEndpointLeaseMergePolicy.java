package com.microjainslee.cluster;

import java.util.Comparator;
import java.util.List;

import org.infinispan.conflict.EntryMergePolicy;
import org.infinispan.container.entries.CacheEntry;

/** A missing replica never defeats a lease, including a released lease. */
public final class SctpEndpointLeaseMergePolicy implements EntryMergePolicy<String, SctpEndpointLease> {
    private static final Comparator<String> NULLABLE_STRING = Comparator.nullsFirst(Comparator.naturalOrder());
    private static final Comparator<SctpEndpointLease> ORDER = Comparator.nullsFirst(
            Comparator.comparingLong(SctpEndpointLease::generation)
                    .thenComparingLong(SctpEndpointLease::revision)
                    .thenComparing(SctpEndpointLease::ownerNodeId)
                    .thenComparing(SctpEndpointLease::ownerMemberId, NULLABLE_STRING)
                    .thenComparing(SctpEndpointLease::homeNodeId)
                    .thenComparing(SctpEndpointLease::returnMemberId, NULLABLE_STRING)
                    .thenComparingLong(SctpEndpointLease::updatedAtEpochMs));

    @Override
    public CacheEntry<String, SctpEndpointLease> merge(CacheEntry<String, SctpEndpointLease> preferred,
            List<CacheEntry<String, SctpEndpointLease>> others) {
        CacheEntry<String, SctpEndpointLease> best = value(preferred) == null ? null : preferred;
        for (var entry : others) {
            if (ORDER.compare(value(entry), value(best)) > 0) {
                best = entry;
            }
        }
        return best;
    }

    private static SctpEndpointLease value(CacheEntry<String, SctpEndpointLease> entry) {
        return entry == null ? null : entry.getValue();
    }
}
