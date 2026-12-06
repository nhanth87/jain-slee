/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.example.ss7clusterlab;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.infinispan.Cache;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryCreated;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryModified;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryRemoved;
import org.infinispan.notifications.cachelistener.event.CacheEntryEvent;

/**
 * Lab diagnostics: every write applied to this node's copy of each running cache
 * (its own and those replicated from the other members), per cache. Divided by the
 * dialogs completed cluster-wide it gives the replicated writes one dialog costs.
 */
final class CacheWriteCounter {

    private final Map<String, LongAdder> writes = new ConcurrentHashMap<>();

    void attach(EmbeddedCacheManager manager) {
        for (String name : manager.getCacheNames()) {
            if (writes.containsKey(name) || !manager.isRunning(name)) {
                continue;                     // idempotent: caches start as the RA activates
            }
            Cache<Object, Object> cache = manager.getCache(name, false);
            if (cache != null) {
                cache.addListener(new Counting(writes.computeIfAbsent(name, k -> new LongAdder())));
            }
        }
    }

    Map<String, Long> snapshot() {
        Map<String, Long> out = new TreeMap<>();
        writes.forEach((k, v) -> out.put(k, v.sum()));
        return out;
    }

    @Listener
    public static final class Counting {
        private final LongAdder counter;

        Counting(LongAdder counter) {
            this.counter = counter;
        }

        @CacheEntryCreated
        @CacheEntryModified
        @CacheEntryRemoved
        public void onWrite(CacheEntryEvent<Object, Object> event) {
            if (!event.isPre()) {
                counter.increment();
            }
        }
    }
}
