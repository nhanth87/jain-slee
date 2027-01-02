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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.infinispan.AdvancedCache;
import org.infinispan.Cache;
import org.infinispan.commons.TimeoutException;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.context.Flag;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryCreated;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryModified;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryRemoved;
import org.infinispan.notifications.cachelistener.annotation.TopologyChanged;
import org.infinispan.notifications.cachelistener.event.CacheEntryEvent;
import org.infinispan.notifications.cachelistener.event.TopologyChangedEvent;
import org.infinispan.partitionhandling.AvailabilityMode;
import org.infinispan.topology.CacheTopology;

import com.microjainslee.api.ProfileID;
import com.microjainslee.api.SharedProfileStore;

/**
 * The Profile rows of the whole cluster, in one replicated cache: every node holds every row,
 * reads are local, a change returns when all nodes have it.
 *
 * <p><b>Atomicity.</b> A change is a compare-and-replace of the row at its primary owner,
 * repeated when another node was faster. A write whose answer was lost is recognized by its
 * id, so nothing is applied twice.
 *
 * <p><b>Split network</b>, {@value #PROP_SPLIT}:
 * <ul>
 *   <li>{@code available} (default): both sides go on; when they meet again the newest
 *       version of each row stays and the older one is lost, including what it counted.</li>
 *   <li>{@code fenced}: the side without a majority cannot change shared Profiles. For
 *       balances and quotas. Needs a third member ({@link ClusterWitness}): with two nodes
 *       alone, losing one stops the writes of the other.</li>
 * </ul>
 * All members, the witness too, must use the same value.
 *
 * <p>{@value #PROP_LOCAL_TABLES} lists tables that stay local to each node, for rows only the
 * node that made them uses (for example one per dialog, at a high rate).
 */
public final class ClusteredProfileStore implements SharedProfileStore {

    public static final String PROP_SPLIT = "microjainslee.profile.split";
    public static final String PROP_LOCAL_TABLES = "microjainslee.profile.local-tables";

    static final String CACHE_NAME = "jainslee.profiles";

    private static final Logger LOG = LogManager.getLogger(ClusteredProfileStore.class);

    /** Separates table and row in a key. The epoch's key has no table. */
    private static final char SEPARATOR = '\u0000';
    private static final String EPOCH_KEY = SEPARATOR + "epoch";
    private static final String EPOCH_FIELD = "id";

    private final ClusterManager cluster;
    private final Cache<String, ProfileRow> cache;
    private final AdvancedCache<String, ProfileRow> local;
    private final Set<String> localTables;
    private final boolean fenced = fenced();
    private final long giveUpNanos;
    private final String epoch;
    private final Changes changes = new Changes();
    private final AtomicLong writeIds =
            new AtomicLong(((long) ThreadLocalRandom.current().nextInt()) << 32);
    private final LongAdder conflicts = new LongAdder();
    private volatile Consumer<ProfileID> changed;
    private volatile Runnable resync;

    public ClusteredProfileStore(ClusterManager cluster) {
        this(cluster, Arrays.stream(System.getProperty(PROP_LOCAL_TABLES, "").split(","))
                .map(String::trim).filter(t -> !t.isEmpty()).collect(Collectors.toSet()));
    }

    /** @param localTables tables that stay local to each node */
    public ClusteredProfileStore(ClusterManager cluster, Collection<String> localTables) {
        this.cluster = Objects.requireNonNull(cluster, "cluster");
        this.localTables = Set.copyOf(localTables);
        this.cache = openCache(cluster);
        this.local = cache.getAdvancedCache().withFlags(Flag.CACHE_MODE_LOCAL);
        // One attempt may last until a dead member is excluded; leave room for a second one.
        this.giveUpNanos = TimeUnit.MILLISECONDS.toNanos(2 * cluster.timing().remoteTimeoutMs());
        ProfileRow mine = ProfileRow.first(Map.of(EPOCH_FIELD, UUID.randomUUID().toString()), 1, writeIds.incrementAndGet());
        ProfileRow first = cache.putIfAbsent(EPOCH_KEY, mine);
        this.epoch = (String) (first == null ? mine : first).fields().get(EPOCH_FIELD);
        cache.addListener(changes);
        LOG.info("Shared profiles: node={} rows={} split={} local tables={}", cluster.getNodeId(),
                local.size() - 1, fenced ? "fenced" : "available", this.localTables);
    }

    static boolean fenced() {
        String value = System.getProperty(PROP_SPLIT, "available").trim();
        return switch (value) {
            case "available" -> false;
            case "fenced" -> true;
            default -> throw new IllegalArgumentException(PROP_SPLIT + " must be available or fenced, not " + value);
        };
    }

    /** A member whose vote counts in {@code fenced} mode but that holds no rows. */
    static void joinVote(ClusterManager cluster) {
        var manager = cluster.getCacheManager();
        var config = new ConfigurationBuilder().read(manager.getCacheConfiguration(CACHE_NAME));
        config.clustering().hash().capacityFactor(0);
        manager.undefineConfiguration(CACHE_NAME);
        manager.defineConfiguration(CACHE_NAME, config.build());
        // Returns only when a member that holds rows has joined; until then there is nothing to vote on.
        Thread.ofVirtual().name("profile-vote").start(() -> {
            openCache(cluster);
            LOG.info("Voting on the shared profiles: node={}", cluster.getNodeId());
        });
    }

    private static Cache<String, ProfileRow> openCache(ClusterManager cluster) {
        return cluster.getFencedCache(CACHE_NAME, CacheMode.REPL_SYNC, new ProfileRowMergePolicy());
    }

    private static String key(ProfileID id) {
        return id.getProfileTableName() + SEPARATOR + id.getProfileName();
    }

    private static Row row(ProfileRow row) {
        return new Row(row.fields(), row.stamp());
    }

    /** Later than the version it replaces even when this node's clock is behind. */
    private static long stampAfter(long previous) {
        return Math.max(previous + 1, System.currentTimeMillis() << 16);
    }

    /** How often a change had to be repeated because another node changed the row first. */
    public long conflicts() {
        return conflicts.sum();
    }

    @Override
    public boolean isShared(String tableName) {
        return !localTables.contains(tableName);
    }

    @Override
    public boolean isWritable() {
        // A process that was frozen may have been replaced meanwhile: its copy can be old.
        return !cluster.isSelfSuspect()
                && (!fenced || cache.getAdvancedCache().getAvailability() == AvailabilityMode.AVAILABLE);
    }

    @Override
    public String epoch() {
        return epoch;
    }

    @Override
    public void onChange(Consumer<ProfileID> newChanged, Runnable newResync) {
        changed = newChanged;
        resync = newResync;
    }

    @Override
    public Row get(ProfileID id) {
        ProfileRow row = local.get(key(id));
        return row == null ? null : row(row);
    }

    @Override
    public Collection<String> names(String tableName) {
        String prefix = tableName + SEPARATOR;
        List<String> names = new ArrayList<>();
        for (String key : local.keySet()) {
            if (key.startsWith(prefix)) {
                names.add(key.substring(prefix.length()));
            }
        }
        return names;
    }

    @Override
    public boolean create(ProfileID id, Map<String, Object> fields) {
        return putIfAbsent(key(id), ProfileRow.first(fields, stampAfter(0), writeIds.incrementAndGet())) == null;
    }

    /** @return the row that was there, or {@code null} when {@code row} is there now */
    private ProfileRow putIfAbsent(String key, ProfileRow row) {
        long write = row.latestWrite();
        try {
            ProfileRow other = cache.putIfAbsent(key, row);
            return other == null || other.madeBy(write) ? null : other;
        } catch (TimeoutException e) {
            ProfileRow now = local.get(key);
            if (now == null) {
                throw e;
            }
            return now.madeBy(write) ? null : now;
        }
    }

    @Override
    public Row update(ProfileID id, Predicate<Map<String, Object>> change) {
        String key = key(id);
        long write = writeIds.incrementAndGet();
        long start = System.nanoTime();
        for (int attempt = 1;; attempt++) {
            ProfileRow current = local.get(key);
            if (current == null) {
                return null;
            }
            if (current.madeBy(write)) {
                return row(current);            // the attempt whose answer was lost did work
            }
            Map<String, Object> fields = new HashMap<>(current.fields());
            if (!change.test(fields)) {
                return row(current);
            }
            ProfileRow next = current.next(fields, stampAfter(current.stamp()), write);
            TimeoutException timeout = null;
            try {
                if (cache.replace(key, current, next)) {
                    return row(next);
                }
                conflicts.increment();
            } catch (TimeoutException e) {
                timeout = e;
            }
            if (System.nanoTime() - start > giveUpNanos) {
                throw timeout != null ? timeout
                        : new TimeoutException("Profile " + id + " was changed by other nodes " + attempt
                                + " times in a row");
            }
            backOff(attempt);
        }
    }

    /** The winner's version reaches this node within a round trip. */
    private static void backOff(int attempt) {
        long micros = 50L << Math.min(attempt, 6);
        LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(
                micros / 2 + ThreadLocalRandom.current().nextLong(micros)));
    }

    @Override
    public void seed(ProfileID id, Row saved) {
        String key = key(id);
        ProfileRow row = ProfileRow.first(saved.fields(), saved.stamp(), writeIds.incrementAndGet());
        ProfileRow current = putIfAbsent(key, row);
        while (current != null && current.stamp() < saved.stamp()) {
            if (cache.replace(key, current, row)) {
                return;
            }
            backOff(1);
            current = local.get(key);
        }
    }

    @Override
    public void remove(ProfileID id) {
        cache.remove(key(id));
    }

    @Override
    public void close() {
        onChange(null, null);
        if (cache.getStatus().allowInvocations()) {
            cache.removeListener(changes);
        }
    }

    @Listener
    final class Changes {

        @CacheEntryCreated
        @CacheEntryModified
        @CacheEntryRemoved
        public void onChange(CacheEntryEvent<String, ProfileRow> event) {
            Consumer<ProfileID> target = changed;
            String key = event.getKey();
            int separator = key.indexOf(SEPARATOR);
            if (target != null && !event.isPre() && separator > 0) {
                target.accept(new ProfileID(key.substring(0, separator), key.substring(separator + 1)));
            }
        }

        /** State transfer and the repair after a split change rows without an entry event. */
        @TopologyChanged
        public void onTopology(TopologyChangedEvent<String, ProfileRow> event) {
            Runnable target = resync;
            if (target != null && !event.isPre() && cache.getAdvancedCache().getDistributionManager()
                    .getCacheTopology().getPhase() == CacheTopology.Phase.NO_REBALANCE) {
                target.run();
            }
        }
    }
}
