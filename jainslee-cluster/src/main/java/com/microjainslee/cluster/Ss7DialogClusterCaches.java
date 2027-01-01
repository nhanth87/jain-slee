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

import java.io.Serializable;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.remoting.transport.Address;
import org.infinispan.Cache;
import org.infinispan.configuration.cache.CacheMode;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Ensures SS7/TCAP dialog affinity caches on an existing {@link ClusterManager}
 * (same EmbeddedCacheManager as SBB/ACNF/MS — never a second fabric).
 *
 * <p>P1: ra-jss7 write-through + sticky command bus use these caches
 * (see {@code docs/adr/0001-ss7-ra-nn-tcap-failover.md}).
 */
public final class Ss7DialogClusterCaches {

    private final ClusterManager clusterManager;
    private final Cache<String, TcapDialogMeta> metaCache;
    private final Cache<String, String> byRemoteCache;
    private final Cache<String, RaDialogOwner> ownerCache;
    private final Cache<String, TcapDialogSnapshotPayload> snapshotCache;
    private final Cache<String, Object> stickyCommandCache;
    private final Cache<String, SctpEndpointLease> endpointLeaseCache;
    private final OrderedAsyncWrites writes = new OrderedAsyncWrites();

    private Ss7DialogClusterCaches(ClusterManager clusterManager) {
        this.clusterManager = clusterManager;
        // Cluster: REPL_SYNC so ownership/meta fences are visible before outbound
        // CONTINUE. Local/R&D: LOCAL — Infinispan rejects clustered modes
        // without a JGroups transport (same pattern as IspnTransportManager).
        CacheMode mode = clusterManager.isClusterMode() ? CacheMode.REPL_SYNC : CacheMode.LOCAL;
        // Sticky commands: DIST_SYNC in cluster so only needed copies move; LOCAL otherwise.
        CacheMode stickyMode = clusterManager.isClusterMode() ? CacheMode.DIST_SYNC : CacheMode.LOCAL;
        this.metaCache = clusterManager.getCache(Ss7DialogCacheNames.TCAP_DIALOG_META, mode);
        this.byRemoteCache = clusterManager.getCache(Ss7DialogCacheNames.TCAP_DIALOG_BY_REMOTE, mode);
        this.ownerCache = clusterManager.getCache(Ss7DialogCacheNames.RA_DIALOG_OWNER, mode);
        this.snapshotCache = clusterManager.getCache(Ss7DialogCacheNames.TCAP_DIALOG_SNAPSHOT, mode);
        this.stickyCommandCache = clusterManager.getCache(Ss7DialogCacheNames.RA_STICKY_COMMANDS, stickyMode);
        this.endpointLeaseCache = ensureEndpointLeaseCache(clusterManager);
    }

    static Cache<String, SctpEndpointLease> ensureEndpointLeaseCache(ClusterManager cm) {
        Cache<String, SctpEndpointLease> cache = cm.getFencedCache(Ss7DialogCacheNames.SCTP_ENDPOINT_LEASE,
                cm.isClusterMode() ? CacheMode.REPL_SYNC : CacheMode.LOCAL, new SctpEndpointLeaseMergePolicy());
        if (cm.isClusterMode()) {
            var config = cache.getCacheConfiguration().clustering();
            if (config.cacheMode() != CacheMode.REPL_SYNC || !config.stateTransfer().awaitInitialTransfer()
                    || config.partitionHandling().whenSplit() != org.infinispan.partitionhandling.PartitionHandling.DENY_READ_WRITES
                    || !(config.partitionHandling().mergePolicy() instanceof SctpEndpointLeaseMergePolicy)) {
                throw new IllegalStateException("Incompatible SCTP endpoint lease cache: stop all old members before upgrade");
            }
        }
        return cache;
    }

    /**
     * Do a majority of the cache's members, this one included, hold exactly this lease?
     * A local read alone is not proof after a merge: a replica the merge failed to repair
     * still names its old owner. Completes as soon as enough members agreed.
     */
    public CompletableFuture<Boolean> confirmEndpointLease(SctpEndpointLease lease, long timeoutMs) {
        var advanced = endpointLeaseCache.getAdvancedCache();
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        if (advanced.getDistributionManager() == null) {
            return CompletableFuture.completedFuture(lease.equals(endpointLeaseCache.get(lease.endpointKey())));
        }
        List<Address> members = advanced.getDistributionManager().getCacheTopology().getActualMembers();
        Address self = advanced.getCacheManager().getAddress();
        List<Address> others = members.stream().filter(m -> !m.equals(self)).toList();
        AtomicInteger votes = new AtomicInteger(1);
        if (votes.get() * 2 > members.size()) {
            return CompletableFuture.completedFuture(true);
        }
        advanced.getCacheManager().executor().filterTargets(others).timeout(timeoutMs, TimeUnit.MILLISECONDS)
                .submitConsumer(new ReadEndpointLease(lease.endpointKey()), (from, held, error) -> {
                    if (error == null && lease.equals(held) && votes.incrementAndGet() * 2 > members.size()) {
                        result.complete(true);
                    }
                })
                .whenComplete((ignored, error) -> result.complete(false));
        return result;
    }

    /** Runs on the other members; reads the replica itself, also while the cache denies reads. */
    static final class ReadEndpointLease implements Function<EmbeddedCacheManager, SctpEndpointLease>, Serializable {
        private static final long serialVersionUID = 1L;
        private final String endpoint;

        ReadEndpointLease(String endpoint) {
            this.endpoint = endpoint;
        }

        @Override
        public SctpEndpointLease apply(EmbeddedCacheManager manager) {
            if (!manager.isRunning(Ss7DialogCacheNames.SCTP_ENDPOINT_LEASE)) {
                return null;
            }
            var entry = manager.<String, SctpEndpointLease>getCache(Ss7DialogCacheNames.SCTP_ENDPOINT_LEASE)
                    .getAdvancedCache().getDataContainer().peek(endpoint);
            return entry == null ? null : entry.getValue();
        }
    }

    /**
     * Idempotent: define (if needed) and return the three SS7 dialog caches.
     */
    public static Ss7DialogClusterCaches ensureCaches(ClusterManager clusterManager) {
        Objects.requireNonNull(clusterManager, "clusterManager");
        return new Ss7DialogClusterCaches(clusterManager);
    }

    public ClusterManager clusterManager() {
        return clusterManager;
    }

    public Cache<String, TcapDialogMeta> metaCache() {
        return metaCache;
    }

    public Cache<String, String> byRemoteCache() {
        return byRemoteCache;
    }

    public Cache<String, RaDialogOwner> ownerCache() {
        return ownerCache;
    }

    /** P2 portable snapshots for CONTINUE takeover (never live DialogImpl). */
    public Cache<String, TcapDialogSnapshotPayload> snapshotCache() {
        return snapshotCache;
    }

    /**
     * Sticky outbound command envelopes ({@code envelopeId → Object}).
     * Values are typed by ra-jss7 ({@code Ss7StickyCommandEnvelope}); stored as
     * {@link Object} so this module stays free of RA imports.
     */
    public Cache<String, Object> stickyCommandCache() {
        return stickyCommandCache;
    }

    /** SCTP {@code ip:port} → lease (n-n endpoint fence). */
    public Cache<String, SctpEndpointLease> endpointLeaseCache() {
        return endpointLeaseCache;
    }

    public void putSnapshot(TcapDialogSnapshotPayload snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        snapshotCache.put(snapshot.dialogKey(), snapshot);
    }

    // ── Async, per-dialog ordered writes (ADR 0007 async consistency model) ──
    //
    // The SS7 worker threads issue these and return: replication completes in the
    // background. Every write for one dialog key (owner, meta, remote index, snapshot)
    // goes through the same ordered lane, so a dialog's remove never overtakes its put.
    // A takeover reads whatever has replicated: a few milliseconds of the newest state
    // may be missing, which a crash loses anyway.

    /** Write-behind of the dialog's TCAP snapshot. */
    public CompletableFuture<Void> putSnapshotAsync(TcapDialogSnapshotPayload snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        return writes.submit(snapshot.dialogKey(),
                () -> snapshotCache.putAsync(snapshot.dialogKey(), snapshot).thenApply(v -> null));
    }

    /** Write-behind of meta and its remote index. */
    public CompletableFuture<Void> putMetaAsync(TcapDialogMeta meta) {
        Objects.requireNonNull(meta, "meta");
        return writes.submit(meta.dialogKey(), () -> {
            CompletableFuture<?> m = metaCache.putAsync(meta.dialogKey(), meta);
            if (meta.remoteOtid() == null) {
                return m.thenApply(v -> null);
            }
            return m.thenCompose(v -> byRemoteCache.putAsync(meta.remoteIndexKey(), meta.dialogKey()))
                    .thenApply(v -> null);
        });
    }

    /** Ownership first write; completes with the owner that was already there, or {@code null}. */
    public CompletableFuture<RaDialogOwner> putOwnerIfAbsentAsync(RaDialogOwner owner) {
        Objects.requireNonNull(owner, "owner");
        return writes.submit(owner.dialogId(), () -> ownerCache.putIfAbsentAsync(owner.dialogId(), owner));
    }

    /** {@link #replaceOwner} without waiting; completes {@code false} when the record changed. */
    public CompletableFuture<Boolean> replaceOwnerAsync(RaDialogOwner expected, RaDialogOwner next) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(next, "next");
        return writes.submit(expected.dialogId(),
                () -> ownerCache.replaceAsync(expected.dialogId(), expected, next));
    }

    /** Dialog closed: drop owner, meta, remote index and snapshot, in that dialog's order. */
    public CompletableFuture<Void> removeDialogAsync(String dialogKey) {
        Objects.requireNonNull(dialogKey, "dialogKey");
        return writes.submit(dialogKey, () -> ownerCache.removeAsync(dialogKey)
                .thenCompose(o -> metaCache.removeAsync(dialogKey))
                .thenCompose(previous -> previous != null && previous.remoteOtid() != null
                        ? byRemoteCache.removeAsync(previous.remoteIndexKey()).thenApply(v -> null)
                        : CompletableFuture.completedFuture(null))
                .thenCompose(v -> snapshotCache.removeAsync(dialogKey))
                .thenApply(v -> null));
    }

    /** Drop a dialog's owner, meta and remote index (not its snapshot), in that dialog's order. */
    public CompletableFuture<Void> removeOwnerAndMetaAsync(String dialogKey) {
        Objects.requireNonNull(dialogKey, "dialogKey");
        return writes.submit(dialogKey, () -> {
            CompletableFuture<?> owner = ownerCache.removeAsync(dialogKey);
            CompletableFuture<?> meta = metaCache.removeAsync(dialogKey)
                    .thenCompose(previous -> previous != null && previous.remoteOtid() != null
                            ? byRemoteCache.removeAsync(previous.remoteIndexKey())
                            : CompletableFuture.completedFuture(null));
            return CompletableFuture.allOf(owner, meta);
        });
    }

    /** Drop a dialog's TCAP snapshot (keyed by its local OTID), in that key's order. */
    public CompletableFuture<Void> removeSnapshotAsync(String snapshotKey) {
        Objects.requireNonNull(snapshotKey, "snapshotKey");
        return writes.submit(snapshotKey,
                () -> snapshotCache.removeAsync(snapshotKey).thenApply(v -> null));
    }

    /** Dialog keys with a write still replicating — tests and diagnostics. */
    public int writesInFlight() {
        return writes.inFlightKeys();
    }

    public TcapDialogSnapshotPayload getSnapshot(String dialogKey) {
        return dialogKey == null ? null : snapshotCache.get(dialogKey);
    }

    public void removeSnapshot(String dialogKey) {
        if (dialogKey != null) {
            snapshotCache.remove(dialogKey);
        }
    }

    /**
     * Put meta and optional remote index. Does not touch ownership.
     */
    public void putMeta(TcapDialogMeta meta) {
        Objects.requireNonNull(meta, "meta");
        metaCache.put(meta.dialogKey(), meta);
        if (meta.remoteOtid() != null) {
            byRemoteCache.put(meta.remoteIndexKey(), meta.dialogKey());
        }
    }

    /** Remove meta and best-effort remote index entry. */
    public void removeMeta(String dialogKey) {
        if (dialogKey == null) {
            return;
        }
        TcapDialogMeta previous = metaCache.remove(dialogKey);
        if (previous != null && previous.remoteOtid() != null) {
            byRemoteCache.remove(previous.remoteIndexKey());
        }
        snapshotCache.remove(dialogKey);
    }

    /**
     * Create ownership if absent ({@code generation == 0} expected for first write).
     *
     * @return {@code true} when this caller installed the first owner
     */
    public boolean tryPutOwnerIfAbsent(RaDialogOwner owner) {
        Objects.requireNonNull(owner, "owner");
        return ownerCache.putIfAbsent(owner.dialogId(), owner) == null;
    }

    /** Upsert ownership (refresh timestamp / same owner). */
    public void putOwner(RaDialogOwner owner) {
        Objects.requireNonNull(owner, "owner");
        ownerCache.put(owner.dialogId(), owner);
    }

    /**
     * ADR 0007 H — refresh an owner record only if it is still exactly
     * {@code expected}. A blind {@code put} let a zombie overwrite the node that
     * took the dialog over.
     */
    public boolean replaceOwner(RaDialogOwner expected, RaDialogOwner next) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(next, "next");
        return ownerCache.replace(expected.dialogId(), expected, next);
    }

    public RaDialogOwner getOwner(String dialogId) {
        return dialogId == null ? null : ownerCache.get(dialogId);
    }

    public void removeOwner(String dialogId) {
        if (dialogId != null) {
            ownerCache.remove(dialogId);
        }
    }

    /**
     * CAS-style ownership transfer: replace {@code expected} with a bumped generation.
     *
     * @return {@code true} when the replace succeeded
     */
    public boolean tryClaimOwnership(RaDialogOwner expected, String newOwnerNodeId, String newRaName,
                                     long updatedAtEpochMs) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(newOwnerNodeId, "newOwnerNodeId");
        RaDialogOwner next = expected.withOwner(
                newOwnerNodeId, newRaName, expected.generation() + 1, updatedAtEpochMs);
        return ownerCache.replace(expected.dialogId(), expected, next);
    }

    /**
     * Claim an SCTP endpoint if absent ({@code generation == 0} first write).
     *
     * @return {@code true} when this caller installed the first lease
     */
    public boolean tryPutEndpointLeaseIfAbsent(SctpEndpointLease lease) {
        Objects.requireNonNull(lease, "lease");
        return endpointLeaseCache.putIfAbsent(lease.endpointKey(), lease) == null;
    }

    public SctpEndpointLease getEndpointLease(String endpointKey) {
        return endpointKey == null ? null : endpointLeaseCache.get(endpointKey);
    }

    /**
     * CAS transfer of an SCTP endpoint lease (VIP takeover fence).
     *
     * @return {@code true} when replace succeeded
     */
    public boolean tryClaimEndpointLease(SctpEndpointLease expected, String newOwnerNodeId, long updatedAtEpochMs) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(newOwnerNodeId, "newOwnerNodeId");
        SctpEndpointLease next = expected.withOwner(
                newOwnerNodeId, expected.generation() + 1, updatedAtEpochMs);
        return endpointLeaseCache.replace(expected.endpointKey(), expected, next);
    }

    public void putEndpointLease(SctpEndpointLease lease) {
        Objects.requireNonNull(lease, "lease");
        endpointLeaseCache.put(lease.endpointKey(), lease);
    }

    public void removeEndpointLease(String endpointKey) {
        if (endpointKey != null) {
            endpointLeaseCache.remove(endpointKey);
        }
    }
}
