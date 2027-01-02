/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.cluster;

import java.util.List;

import org.infinispan.conflict.EntryMergePolicy;
import org.infinispan.container.entries.CacheEntry;

/**
 * After a split the newest version of a row stays. A row only one side has stays too: nothing
 * tells a row created during the split from one removed during it, and a user that comes back
 * does less harm than one that is lost.
 */
final class ProfileRowMergePolicy implements EntryMergePolicy<String, ProfileRow> {

    @Override
    public CacheEntry<String, ProfileRow> merge(CacheEntry<String, ProfileRow> preferred,
            List<CacheEntry<String, ProfileRow>> others) {
        CacheEntry<String, ProfileRow> best = preferred;
        for (var entry : others) {
            if (stamp(entry) > stamp(best)) {
                best = entry;
            }
        }
        return best;
    }

    private static long stamp(CacheEntry<String, ProfileRow> entry) {
        return entry == null || entry.getValue() == null ? -1 : entry.getValue().stamp();
    }
}
