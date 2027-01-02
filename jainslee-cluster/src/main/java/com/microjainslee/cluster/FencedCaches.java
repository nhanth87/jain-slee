/*
 * micro-jainslee 1.1.0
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

import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.Cache;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.parsing.ConfigurationBuilderHolder;
import org.infinispan.conflict.EntryMergePolicy;
import org.infinispan.context.Flag;
import org.infinispan.factories.ComponentRegistry;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachelistener.annotation.TopologyChanged;
import org.infinispan.notifications.cachelistener.event.TopologyChangedEvent;
import org.infinispan.partitionhandling.PartitionHandling;
import org.infinispan.statetransfer.CommitManager;
import org.infinispan.topology.CacheTopology;

/**
 * The caches that decide ownership, and the shared Profiles, defined on every member before it joins a view.
 *
 * <p>The coordinator picks a cache's partition handling when the first member opens it,
 * from the <em>coordinator's own</em> configuration of that cache. A coordinator without
 * one silently uses "stay available": {@code DENY_READ_WRITES} asked for by the others has
 * no effect and an isolated node goes on believing it owns everything. That happened
 * whenever the witness, or the second node, opened the cache first.
 */
final class FencedCaches {

    static final String DIALOG_LEASES = RaDialogLeaseCaches.cacheNameFor("*");

    private FencedCaches() {
    }

    /**
     * Infinispan 15.2.6 starts tracking writes for a conflict resolution and stops only when a
     * rebalance ends. A merge without one leaves it on: each normal write then marks its key
     * "do not overwrite", and the next merge's repair of that key is discarded without an
     * error. The member that was cut off keeps its old lease and both believe they own it.
     */
    static void repairEveryMerge(Cache<?, ?> cache) {
        cache.addListener(new TrackingReset(ComponentRegistry.componentOf(cache, CommitManager.class)));
    }

    @Listener
    static final class TrackingReset {
        private final CommitManager commits;

        TrackingReset(CommitManager commits) {
            this.commits = commits;
        }

        @TopologyChanged
        public void onTopologyChanged(TopologyChangedEvent<?, ?> event) {
            var topology = event.getCache().getAdvancedCache().getDistributionManager().getCacheTopology();
            // No transfer and no conflict resolution runs in this phase: nothing to track.
            if (!event.isPre() && topology.getPhase() == CacheTopology.Phase.NO_REBALANCE) {
                commits.stopTrack(Flag.PUT_FOR_STATE_TRANSFER);
            }
        }
    }

    private static Map<String, EntryMergePolicy<?, ?>> policies() {
        Map<String, EntryMergePolicy<?, ?>> all = new LinkedHashMap<>();
        all.put(DIALOG_LEASES, new RaDialogLeaseMergePolicy());
        all.put(Ss7DialogCacheNames.SCTP_ENDPOINT_LEASE, new SctpEndpointLeaseMergePolicy());
        all.put(ClusteredProfileStore.CACHE_NAME, new ProfileRowMergePolicy());
        return all;
    }

    private static ConfigurationBuilder config(String name, EntryMergePolicy<?, ?> policy, ClusterTiming timing) {
        ConfigurationBuilder builder = ClusterManager.clustered(CacheMode.REPL_SYNC, true, policy, timing);
        if (name.equals(Ss7DialogCacheNames.SCTP_ENDPOINT_LEASE)) {
            // After a split or a lost coordinator Infinispan compares the replicas one segment
            // per round trip, and a takeover waits for it: 2-3 s with the default 256. One
            // entry per SS7 link needs one segment.
            builder.clustering().hash().numSegments(1);
        }
        if (name.equals(ClusteredProfileStore.CACHE_NAME)) {
            builder.clustering().hash().numSegments(32);
            if (!ClusteredProfileStore.fenced()) {
                builder.clustering().partitionHandling().whenSplit(PartitionHandling.ALLOW_READ_WRITES);
            }
        }
        return builder;
    }

    static void define(ConfigurationBuilderHolder holder, ClusterTiming timing) {
        policies().forEach((name, policy) -> holder.newConfigurationBuilder(name)
                .read(config(name, policy, timing).build())
                .template(name.indexOf('*') >= 0));
    }

    static void define(EmbeddedCacheManager manager, ClusterTiming timing) {
        policies().forEach((name, policy) -> {
            if (manager.getCacheConfiguration(name) == null) {
                manager.defineConfiguration(name, config(name, policy, timing)
                        .template(name.indexOf('*') >= 0).build());
            }
        });
    }
}
