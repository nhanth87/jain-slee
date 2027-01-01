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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.infinispan.Cache;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.commons.TimeoutException;
import org.infinispan.partitionhandling.AvailabilityException;
import org.infinispan.partitionhandling.AvailabilityMode;

/**
 * ADR 0007 D3 / D12 — leased dialog ownership and the transmit fence.
 *
 * <h2>Model</h2>
 * <ul>
 *   <li><b>Claim before send.</b> A node claims the activity id
 *       ({@code putIfAbsent}) <em>before</em> the dialog-creating command goes on
 *       the wire. A client retry of the same activity id on another node loses
 *       the claim and is refused — one MAP transaction, not two.</li>
 *   <li><b>Heartbeat.</b> The owner renews its leases on a timer, so a TCAP
 *       dialog that is quiet for a minute is not mistaken for a dead owner.</li>
 *   <li><b>Takeover is lazy.</b> Nobody reassigns leases in the background. A
 *       node takes a dialog over only when traffic for it actually arrives and
 *       it can import the dialog ({@link #takeOver}); the lease then moves with
 *       {@code generation + 1}. A background reaper that hands leases to
 *       whichever node sweeps first points ownership at a node that does not
 *       hold the TCAP dialog.</li>
 *   <li><b>Takeover needs the owner gone from the view</b>, not an expired
 *       timestamp: expiry is written with the owner's clock and compared with
 *       ours, so it would make ownership depend on clock skew.</li>
 *   <li><b>Transmit fence.</b> {@link #mayTransmit} is checked before every
 *       send on an existing dialog: still ours, same boot epoch, not expired by
 *       our own clock. The cache is fenced ({@link ClusterManager#getFencedCache}):
 *       on the minority side of a partition every read throws
 *       {@link AvailabilityException}, which the fence turns into "do not send".
 *       That is what stops a partitioned-but-alive zombie.</li>
 *   <li><b>Reaper = garbage collection only.</b> It deletes leases whose owner
 *       left the view and that expired a full TTL ago — dialogs nobody will
 *       continue.</li>
 * </ul>
 *
 * <p>
 * The lease cache is REPL_SYNC: every check is a local read, so the fence costs
 * one hash lookup per transmit, not a network round trip.
 *
 * <h2>Async consistency model (per-dialog OTID leases)</h2>
 * The SS7 hot path never waits for replication. {@link #claimAsync} records the
 * lease in this node's table ({@code held}) at once and replicates it in the
 * background; a refusal found on completion (an older incarnation of this node
 * still holds the OTID) revokes it. {@link #mayTransmit} answers from that table:
 * the lease is ours, unexpired by our own clock, its replicated copy (a local read)
 * is not someone else's, and the lease cache is
 * {@link AvailabilityMode#AVAILABLE AVAILABLE} on this node — a partition minority
 * sees {@code DEGRADED_MODE} immediately, a purely local check. The heartbeat
 * renews asynchronously and moves the local expiry only once the cluster acked the
 * renewal, so a node cut off from the majority stops transmitting within one TTL
 * even if it never noticed the split. Activity claims (one MAP transaction per
 * client activity id) and {@link #takeOver} stay synchronous: they decide between
 * two live nodes and are off the per-message path.
 */
public final class RaDialogLeaseCaches {

    private static final Logger LOG = LogManager.getLogger(RaDialogLeaseCaches.class);

    /** Lease cache name, one per RA so unrelated protocols cannot collide. */
    public static String cacheNameFor(String raName) {
        return "ra-" + raName + "-lease";
    }

    /** Default lease TTL. Must exceed the heartbeat period with margin. */
    public static final long DEFAULT_LEASE_TTL_MS = 60_000L;

    /** Default garbage-collection sweep period. */
    public static final long DEFAULT_SWEEP_PERIOD_MS = 15_000L;

    private final ClusterManager clusterManager;
    private final String raName;
    private final String localNodeId;
    private final long bootEpochMs;
    private final long leaseTtlMs;
    private final Cache<String, RaDialogLease> cache;
    private final AtomicLong claimsRefused = new AtomicLong();
    private final AtomicLong takeoversOk = new AtomicLong();
    private final AtomicLong takeoversRefused = new AtomicLong();
    private final AtomicLong fenceBlocked = new AtomicLong();
    private final AtomicLong orphansCollected = new AtomicLong();
    private final AtomicLong staleReleased = new AtomicLong();
    private volatile ScheduledExecutorService scheduler;
    private volatile java.util.function.Predicate<String> localLiveness;
    /** Leases this incarnation holds, as last acknowledged (or optimistically claimed). */
    private final ConcurrentHashMap<String, RaDialogLease> held = new ConcurrentHashMap<>();
    /** Leases held locally whose replication was left to {@link #publish} (write-behind). */
    private final java.util.Set<String> unpublished = ConcurrentHashMap.newKeySet();
    private final OrderedAsyncWrites writes = new OrderedAsyncWrites();

    private RaDialogLeaseCaches(ClusterManager clusterManager, String raName, String localNodeId,
                                long bootEpochMs, long leaseTtlMs, Cache<String, RaDialogLease> cache) {
        this.clusterManager = clusterManager;
        this.raName = raName;
        this.localNodeId = localNodeId;
        this.bootEpochMs = bootEpochMs;
        this.leaseTtlMs = leaseTtlMs;
        this.cache = cache;
    }

    public static RaDialogLeaseCaches create(ClusterManager cm, String raName) {
        return create(cm, raName, DEFAULT_LEASE_TTL_MS);
    }

    public static RaDialogLeaseCaches create(ClusterManager cm, String raName, long leaseTtlMs) {
        RaDialogLeaseCaches caches = createUnscheduled(cm, raName, leaseTtlMs);
        caches.startTimers();
        return caches;
    }

    /** Same as {@link #create} without the heartbeat / GC timers — tests drive them by hand. */
    static RaDialogLeaseCaches createUnscheduled(ClusterManager cm, String raName, long leaseTtlMs) {
        if (cm == null) {
            throw new IllegalArgumentException("clusterManager is required");
        }
        String nodeId = cm.getNodeId();
        if (nodeId == null || nodeId.isBlank()) {
            nodeId = "local-" + raName;
        }
        Cache<String, RaDialogLease> cache =
                cm.getFencedCache(cacheNameFor(raName), CacheMode.REPL_SYNC, new RaDialogLeaseMergePolicy());
        return new RaDialogLeaseCaches(cm, raName, nodeId, System.currentTimeMillis(), leaseTtlMs, cache);
    }

    private void startTimers() {
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ra-lease-" + raName);
            t.setDaemon(true);
            return t;
        });
        long heartbeatMs = Math.max(1_000L, leaseTtlMs / 3);
        ex.scheduleWithFixedDelay(() -> safely("heartbeat", () -> heartbeat()),
                heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
        ex.scheduleWithFixedDelay(() -> safely("orphan sweep", () -> collectOrphans()),
                DEFAULT_SWEEP_PERIOD_MS, DEFAULT_SWEEP_PERIOD_MS, TimeUnit.MILLISECONDS);
        this.scheduler = ex;
    }

    public void stop() {
        ScheduledExecutorService ex = this.scheduler;
        if (ex != null) {
            ex.shutdownNow();
            this.scheduler = null;
        }
    }

    public String localNodeId() {
        return localNodeId;
    }

    /**
     * Tell the heartbeat which of our leases still protect something alive on
     * this node. Without it the heartbeat renews every lease we ever claimed, so
     * one missed {@link #release} (dialog ended through a path that did not
     * release, send failed after the claim) is renewed forever and never
     * collected — collection only looks at leases of absent owners.
     */
    public void setLocalLiveness(java.util.function.Predicate<String> alive) {
        this.localLiveness = alive;
    }

    public long bootEpochMs() {
        return bootEpochMs;
    }

    public long leaseTtlMs() {
        return leaseTtlMs;
    }

    /**
     * Claim a brand-new activity. First writer wins.
     *
     * @return {@code false} when another incarnation holds it, or when this node
     *         is on the minority side of a partition
     */
    public boolean tryClaim(String activityId) {
        try {
            RaDialogLease mine = RaDialogLease.claim(activityId, localNodeId, raName,
                    bootEpochMs, System.currentTimeMillis(), leaseTtlMs);
            RaDialogLease prior = cache.putIfAbsent(activityId, mine);
            if (prior == null) {
                held.put(activityId, mine);
                return true;
            }
            if (prior.stillOwnedBy(localNodeId, bootEpochMs)) {
                held.put(activityId, prior);
                return true;
            }
            if (localNodeId.equals(prior.ownerNodeId()) && prior.ownerBootEpochMs() < bootEpochMs) {
                // Our own previous incarnation (restart): its dialogs died with it and
                // this node now reuses its OTID range. Supersede with generation + 1.
                RaDialogLease next = prior.reclaimedBy(localNodeId, raName, bootEpochMs,
                        System.currentTimeMillis(), leaseTtlMs);
                if (cache.replace(activityId, prior, next)) {
                    held.put(activityId, next);
                    return true;
                }
            }
            claimsRefused.incrementAndGet();
            return false;
        } catch (AvailabilityException | TimeoutException e) {
            claimsRefused.incrementAndGet();
            LOG.warn("[{}] claim of {} refused: lease cache unavailable (partition minority?)", raName, activityId);
            return false;
        }
    }

    /**
     * Claim the lease of a dialog this node just opened (its OTID is from this node's
     * range), without waiting for replication. The lease is ours locally at once;
     * if the cluster answers that an older incarnation of this node still holds it,
     * that one is superseded (generation + 1); any other refusal revokes the local
     * lease and the dialog's next transmit is fenced.
     *
     * @return {@code false} only when this node is already on the minority side
     */
    public boolean claimAsync(String activityId) {
        if (!claimLocal(activityId)) {
            return false;
        }
        publish(activityId);
        return true;
    }

    /**
     * {@link #claimAsync} without the replication: the lease is ours locally (the
     * transmit fence reads the local table) and reaches the cluster when
     * {@link #publish} is called, from a write-behind lane. A dialog that ends before
     * then is {@link #release released} without a single cluster write.
     *
     * @return {@code false} only when this node is already on the minority side
     */
    public boolean claimLocal(String activityId) {
        if (!available()) {
            claimsRefused.incrementAndGet();
            LOG.warn("[{}] claim of {} refused: lease cache unavailable (partition minority?)", raName, activityId);
            return false;
        }
        RaDialogLease mine = RaDialogLease.claim(activityId, localNodeId, raName,
                bootEpochMs, System.currentTimeMillis(), leaseTtlMs);
        // Idempotent: one dialog is claimed from more than one event (TC-BEGIN and the
        // first event of its session). A second claim used to replace the local lease
        // with a new object while the cache kept the first one, so the next renewal's
        // CAS failed and revoked a lease that was ours ("renewal refused").
        if (held.putIfAbsent(activityId, mine) == null) {
            unpublished.add(activityId);
        }
        return true;
    }

    /** Replicate a lease claimed with {@link #claimLocal}. A no-op once done, or once released. */
    public void publish(String activityId) {
        if (!unpublished.remove(activityId)) {
            return;
        }
        RaDialogLease mine = held.get(activityId);
        if (mine == null) {
            return;
        }
        // Decided when the write starts, in the lease's order: a release that came first
        // has already taken the lease out of the local table, and nothing is written.
        writes.submit(activityId, () -> held.get(activityId) == mine
                        ? cache.putIfAbsentAsync(activityId, mine)
                        : CompletableFuture.<RaDialogLease>completedFuture(null))
                .whenComplete((prior, error) -> onClaimAcked(activityId, mine, prior, error));
    }

    private void onClaimAcked(String activityId, RaDialogLease mine, RaDialogLease prior, Throwable error) {
        if (error != null) {
            revoke(activityId, mine, "claim not replicated: " + error);
            return;
        }
        if (prior == null || prior.stillOwnedBy(localNodeId, bootEpochMs)) {
            return;
        }
        if (localNodeId.equals(prior.ownerNodeId()) && prior.ownerBootEpochMs() < bootEpochMs) {
            RaDialogLease next = prior.reclaimedBy(localNodeId, raName, bootEpochMs,
                    System.currentTimeMillis(), leaseTtlMs);
            writes.submit(activityId, () -> cache.replaceAsync(activityId, prior, next))
                    .whenComplete((won, e) -> {
                        if (e == null && Boolean.TRUE.equals(won)) {
                            held.replace(activityId, mine, next);
                        } else {
                            revoke(activityId, mine, "previous incarnation's lease not superseded");
                        }
                    });
            return;
        }
        revoke(activityId, mine, "held by " + prior);
    }

    private void revoke(String activityId, RaDialogLease mine, String why) {
        if (held.remove(activityId, mine)) {
            unpublished.remove(activityId);
            claimsRefused.incrementAndGet();
            LOG.warn("[{}] lease {} revoked: {}", raName, activityId, why);
        }
    }

    /**
     * This node can reach a majority of the lease cache's members. Local state only:
     * Infinispan's partition handling flips it to {@code DEGRADED_MODE} on the
     * minority side as soon as the view splits, and a node that was frozen distrusts
     * itself until a majority confirms it ({@link ClusterManager#isSelfSuspect()}).
     */
    public boolean available() {
        return !clusterManager.isSelfSuspect()
                && cache.getAdvancedCache().getAvailability() == AvailabilityMode.AVAILABLE;
    }

    /**
     * The transmit fence. Call immediately before writing to the wire for an
     * existing dialog.
     *
     * <p>
     * An activity with no lease at all is claimed now (a dialog opened before
     * the lease layer was wired, or an inbound BEGIN); that claim is the same
     * first-writer-wins check.
     *
     * @return {@code true} only when this incarnation owns an unexpired lease and
     *         the cache is available
     */
    public boolean mayTransmit(String activityId) {
        if (!available()) {
            fenceBlocked.incrementAndGet();
            LOG.warn("[{}] FENCE: not transmitting on {} — lease cache unavailable (partition minority)",
                    raName, activityId);
            return false;
        }
        RaDialogLease mine = held.get(activityId);
        if (mine != null) {
            // The replicated copy is a local read. Absent = our claim is still in flight.
            // Someone else's = taken over while we were cut off (a healed zombie): revoke.
            RaDialogLease replicated = cache.get(activityId);
            if (replicated != null && !replicated.stillOwnedBy(localNodeId, bootEpochMs)) {
                revoke(activityId, mine, "lease now held by " + replicated);
                fenceBlocked.incrementAndGet();
                LOG.warn("[{}] FENCE: not transmitting on {} — lease is {}", raName, activityId, replicated);
                return false;
            }
            if (!mine.isExpired(System.currentTimeMillis())) {
                return true;
            }
            fenceBlocked.incrementAndGet();
            LOG.warn("[{}] FENCE: not transmitting on {} — lease expired without an acked renewal: {}",
                    raName, activityId, mine);
            return false;
        }
        try {
            RaDialogLease lease = cache.get(activityId);
            if (lease == null) {
                if (claimAsync(activityId)) {
                    return true;
                }
                fenceBlocked.incrementAndGet();
                return false;
            }
            if (lease.stillOwnedBy(localNodeId, bootEpochMs) && !lease.isExpired(System.currentTimeMillis())) {
                return true;
            }
            fenceBlocked.incrementAndGet();
            LOG.warn("[{}] FENCE: not transmitting on {} — lease is {}", raName, activityId, lease);
            return false;
        } catch (AvailabilityException | TimeoutException e) {
            fenceBlocked.incrementAndGet();
            LOG.warn("[{}] FENCE: not transmitting on {} — lease cache unavailable (partition minority)",
                    raName, activityId);
            return false;
        }
    }

    /**
     * Take an activity over because its traffic arrived here and its owner is
     * gone. Succeeds when the lease is ours already, absent, or held by a node
     * that is not in the view; the CAS on the exact prior value makes two
     * survivors racing unable to both win.
     */
    public boolean takeOver(String activityId) {
        try {
            RaDialogLease lease = cache.get(activityId);
            long now = System.currentTimeMillis();
            if (lease == null) {
                RaDialogLease claim = RaDialogLease.claim(activityId, localNodeId, raName, bootEpochMs, now, leaseTtlMs);
                boolean claimed = cache.putIfAbsent(activityId, claim) == null;
                if (claimed) {
                    held.put(activityId, claim);
                }
                return count(claimed, activityId, null);
            }
            if (lease.stillOwnedBy(localNodeId, bootEpochMs)) {
                held.put(activityId, lease);
                return true;
            }
            if (clusterManager.isNodePresent(lease.ownerNodeId())) {
                return count(false, activityId, lease);
            }
            RaDialogLease next = lease.reclaimedBy(localNodeId, raName, bootEpochMs, now, leaseTtlMs);
            boolean won = cache.replace(activityId, lease, next);
            if (won) {
                held.put(activityId, next);
                LOG.info("[{}] took over activity={} from absent node={} (gen {} -> {})",
                        raName, activityId, lease.ownerNodeId(), lease.generation(), next.generation());
            }
            return count(won, activityId, lease);
        } catch (AvailabilityException | TimeoutException e) {
            takeoversRefused.incrementAndGet();
            LOG.warn("[{}] takeover of {} refused: lease cache unavailable (partition minority)", raName, activityId);
            return false;
        }
    }

    private boolean count(boolean ok, String activityId, RaDialogLease was) {
        if (ok) {
            takeoversOk.incrementAndGet();
        } else {
            takeoversRefused.incrementAndGet();
            LOG.info("[{}] takeover of {} refused (lease {})", raName, activityId, was);
        }
        return ok;
    }

    /** Extend our own lease. A no-op when we no longer own it. */
    public boolean renew(String activityId) {
        try {
            RaDialogLease current = cache.get(activityId);
            if (current == null || !current.stillOwnedBy(localNodeId, bootEpochMs)) {
                return false;
            }
            RaDialogLease next = current.renewed(System.currentTimeMillis(), leaseTtlMs);
            if (cache.replace(activityId, current, next)) {
                held.put(activityId, next);
                return true;
            }
            return false;
        } catch (AvailabilityException | TimeoutException e) {
            return false;
        }
    }

    /** @return the current lease, or {@code null} (also when unavailable). */
    public RaDialogLease lookup(String activityId) {
        if (activityId == null) {
            return null;
        }
        try {
            return cache.get(activityId);
        } catch (AvailabilityException | TimeoutException e) {
            return null;
        }
    }

    public boolean isLocalOwner(String activityId) {
        RaDialogLease lease = lookup(activityId);
        return lease != null && lease.stillOwnedBy(localNodeId, bootEpochMs)
                && !lease.isExpired(System.currentTimeMillis());
    }

    /** Dialog ended: drop our lease (only if it is still ours). */
    public void release(String activityId) {
        RaDialogLease mine = held.remove(activityId);
        if (mine != null) {
            if (unpublished.remove(activityId)) {
                return;                       // never replicated: nothing to remove
            }
            // Conditional on our latest acked value: never removes a lease another
            // node took over meanwhile. Ordered after this lease's claim and renewals.
            writes.submit(activityId, () -> cache.removeAsync(activityId, mine))
                    .whenComplete((removed, e) -> {
                        if (e != null) {
                            LOG.debug("[{}] release of {} not replicated: {}", raName, activityId, e.toString());
                        }
                    });
            return;
        }
        try {
            RaDialogLease current = cache.get(activityId);
            if (current != null && current.stillOwnedBy(localNodeId, bootEpochMs)) {
                cache.remove(activityId, current);
            }
        } catch (AvailabilityException | TimeoutException e) {
            LOG.debug("[{}] release of {} deferred: lease cache unavailable", raName, activityId);
        }
    }

    /** @return every lease this node currently owns, for heartbeat sweeps. */
    public List<RaDialogLease> localLeases() {
        List<RaDialogLease> out = new ArrayList<>();
        for (Map.Entry<String, RaDialogLease> e : cache.entrySet()) {
            RaDialogLease lease = e.getValue();
            if (lease != null && lease.stillOwnedBy(localNodeId, bootEpochMs)) {
                out.add(lease);
            }
        }
        return out;
    }

    /**
     * Renew leases for every dialog we own that is past half its TTL, so a quiet
     * dialog is not mistaken for a dead owner.
     *
     * @return leases renewed by this call
     */
    public int heartbeat() {
        int renewing = 0;
        long now = System.currentTimeMillis();
        java.util.function.Predicate<String> alive = this.localLiveness;
        for (Map.Entry<String, RaDialogLease> e : held.entrySet()) {
            String id = e.getKey();
            RaDialogLease lease = e.getValue();
            if (lease.leaseExpiresAtEpochMs() - now > leaseTtlMs / 2) {
                continue;
            }
            if (alive != null && !alive.test(id)) {
                if (held.remove(id, lease)) {
                    staleReleased.incrementAndGet();
                    if (!unpublished.remove(id)) {
                        writes.submit(id, () -> cache.removeAsync(id, lease));
                    }
                }
                continue;
            }
            if (unpublished.contains(id)) {
                // Half a TTL old and its write-behind lane has not replicated it: a
                // renewal would find nothing to replace. Replicate it now.
                publish(id);
                continue;
            }
            RaDialogLease next = lease.renewed(now, leaseTtlMs);
            renewing++;
            writes.submit(id, () -> cache.replaceAsync(id, lease, next)).whenComplete((ok, err) -> {
                if (err == null && Boolean.TRUE.equals(ok)) {
                    held.replace(id, lease, next);         // the local expiry moves only on ack
                } else if (err == null) {
                    revoke(id, lease, "renewal refused: no longer ours");
                }
                // err (minority / timeout): keep the old expiry — the lease runs out.
            });
        }
        return renewing;
    }

    /**
     * Delete leases whose owner left the view and that expired at least one TTL
     * ago. Never assigns ownership.
     *
     * @return ids removed by this call
     */
    public List<String> collectOrphans() {
        long now = System.currentTimeMillis();
        List<String> removed = new ArrayList<>();
        for (Map.Entry<String, RaDialogLease> e : cache.entrySet()) {
            RaDialogLease lease = e.getValue();
            if (lease == null || lease.stillOwnedBy(localNodeId, bootEpochMs)) {
                continue;
            }
            if (now < lease.leaseExpiresAtEpochMs() + leaseTtlMs) {
                continue;
            }
            if (clusterManager.isNodePresent(lease.ownerNodeId())) {
                continue;
            }
            if (cache.remove(e.getKey(), lease)) {
                removed.add(e.getKey());
                orphansCollected.incrementAndGet();
            }
        }
        if (!removed.isEmpty()) {
            LOG.info("[{}] collected {} orphaned dialog leases", raName, removed.size());
        }
        return removed;
    }

    private void safely(String what, Runnable task) {
        try {
            task.run();
        } catch (AvailabilityException | TimeoutException e) {
            LOG.debug("[{}] {} skipped: lease cache unavailable", raName, what);
        } catch (RuntimeException e) {
            LOG.warn("[{}] {} failed", raName, what, e);
        }
    }

    /** Claims refused because another incarnation held the activity. */
    public long claimsRefused() {
        return claimsRefused.get();
    }

    public long takeoversOk() {
        return takeoversOk.get();
    }

    public long takeoversRefused() {
        return takeoversRefused.get();
    }

    /** Transmits blocked by the fence — non-zero on a zombie / partition minority. */
    public long fenceBlocked() {
        return fenceBlocked.get();
    }

    public long orphansCollected() {
        return orphansCollected.get();
    }

    /** Own leases dropped by the heartbeat because nothing local used them any more. */
    public long staleReleased() {
        return staleReleased.get();
    }

    @Override
    public String toString() {
        return "RaDialogLeaseCaches[ra=" + raName + ", node=" + localNodeId
                + ", bootEpochMs=" + bootEpochMs + ", ttlMs=" + leaseTtlMs + "]";
    }

    /** Total lease records currently in the cache (owned by us and others). */
    public int leaseCount() {
        return cache.size();
    }

    /** Number of leases in the cache owned by another node. */
    public int remoteLeaseCount() {
        int n = 0;
        for (RaDialogLease lease : cache.values()) {
            if (lease != null && !lease.stillOwnedBy(localNodeId, bootEpochMs)) {
                n++;
            }
        }
        return n;
    }
}
