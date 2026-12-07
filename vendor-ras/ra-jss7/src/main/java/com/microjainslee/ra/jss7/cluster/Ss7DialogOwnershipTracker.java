/*
 * micro-jainslee 1.2.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.jss7.cluster;

import com.microjainslee.cluster.RaDialogOwner;
import com.microjainslee.cluster.Ss7DialogClusterCaches;
import com.microjainslee.cluster.TcapDialogMeta;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Write-through tracker for SS7 dialog ownership / meta (ADR 0001 P1).
 *
 * <p>Always keeps a node-local map. When {@link Ss7DialogClusterCaches} is
 * present, also mirrors into Infinispan. Null-safe when no cluster is bound
 * (single-JVM / R&amp;D).
 *
 * <p>Does <strong>not</strong> store jSS7 {@code DialogImpl} — only POJO meta.
 *
 * <p>Async consistency model (ADR 0007): the local maps are this node's truth and are
 * updated before returning; the Infinispan mirror is written behind, in per-dialog
 * order, and reconciled when the write completes (a first-owner race lost, or a
 * refresh refused because another node took the dialog over). The SS7 worker threads
 * never wait for replication.
 *
 * <p>With {@link #deferReplication} the tracker does not write to the cluster itself: it
 * reports which dialog changed, and a write-behind lane calls {@link #replicate} and
 * {@link #removeReplicated} from its own thread.
 */
public final class Ss7DialogOwnershipTracker {

    private static final Logger LOG = LogManager.getLogger(Ss7DialogOwnershipTracker.class);

    private final String localNodeId;
    private final String raName;
    private final int localPc;
    private final int localSsn;
    private final Ss7DialogClusterCaches clusterCaches; // nullable
    private final ConcurrentMap<String, RaDialogOwner> localOwners = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, TcapDialogMeta> localMeta = new ConcurrentHashMap<>();
    /** Set: cluster writes are left to a write-behind lane, told here which dialog changed. */
    private volatile java.util.function.Consumer<String> changed;

    public Ss7DialogOwnershipTracker(
            String localNodeId,
            String raName,
            int localPc,
            int localSsn,
            Ss7DialogClusterCaches clusterCaches) {
        this.localNodeId = Objects.requireNonNull(localNodeId, "localNodeId");
        this.raName = Objects.requireNonNull(raName, "raName");
        this.localPc = localPc;
        this.localSsn = localSsn;
        this.clusterCaches = clusterCaches;
    }

    /** Local-only tracker (no Infinispan). */
    public static Ss7DialogOwnershipTracker localOnly(
            String localNodeId, String raName, int localPc, int localSsn) {
        return new Ss7DialogOwnershipTracker(localNodeId, raName, localPc, localSsn, null);
    }

    public String localNodeId() {
        return localNodeId;
    }

    public String raName() {
        return raName;
    }

    public boolean isClustered() {
        return clusterCaches != null;
    }

    /**
     * Leave the cluster writes to a write-behind lane. From now on a change only updates
     * the local maps and calls {@code onChange} with the dialog id; the lane replicates
     * with {@link #replicate} and removes with {@link #removeReplicated}.
     */
    public void deferReplication(java.util.function.Consumer<String> onChange) {
        this.changed = onChange;
    }

    /**
     * Write-behind: replicate the dialog's owner (the first time) and its meta (when it
     * changed since {@code written}).
     *
     * @param written the meta this method returned last time for the dialog, {@code null}
     *                when nothing of it was replicated yet
     * @return the meta now replicated; {@code written} unchanged when the dialog is no
     *         longer tracked here
     */
    public TcapDialogMeta replicate(String dialogId, TcapDialogMeta written) {
        RaDialogOwner owner = localOwners.get(dialogId);
        TcapDialogMeta meta = localMeta.get(dialogId);
        if (clusterCaches == null || owner == null || meta == null) {
            return written;
        }
        if (written == null) {
            clusterCaches.putOwnerIfAbsentAsync(owner)
                    .whenComplete((existing, error) -> onOwnerFirstWrite(dialogId, owner, existing, error));
        }
        if (meta != written) {
            clusterCaches.putMetaAsync(meta);
        }
        return meta;
    }

    /** Write-behind: the dialog closed after {@link #replicate} wrote its owner and meta. */
    public void removeReplicated(String dialogId) {
        if (clusterCaches != null) {
            clusterCaches.removeOwnerAndMetaAsync(dialogId);
        }
    }

    /**
     * Claim ownership on first sight of a dialog (inbound Begin or outbound create).
     *
     * <p>Idempotent: the RA opens an inbound dialog from its TC-BEGIN and again from the
     * MAP session that BEGIN creates. A second open only merges what it adds (remote
     * address, correlation id) — it never writes the owner again.
     */
    public void onDialogOpened(
            String dialogId,
            long localOtid,
            byte[] remoteOtid,
            int remotePc,
            int remoteSsn,
            String trState,
            String correlationId) {
        if (dialogId == null || dialogId.isBlank() || "?".equals(dialogId)) {
            return;
        }
        long now = System.currentTimeMillis();
        RaDialogOwner owner = new RaDialogOwner(dialogId, localNodeId, raName, 0L, now);
        RaDialogOwner already = localOwners.putIfAbsent(dialogId, owner);
        if (already != null) {
            updateMeta(dialogId, already, trState, remoteOtid, remotePc, remoteSsn, correlationId, now);
            return;
        }
        java.util.function.Consumer<String> deferred = this.changed;
        if (clusterCaches != null && deferred == null) {
            clusterCaches.putOwnerIfAbsentAsync(owner)
                    .whenComplete((existing, error) -> onOwnerFirstWrite(dialogId, owner, existing, error));
        }
        TcapDialogMeta meta = new TcapDialogMeta(
                dialogId, localOtid, remoteOtid, localPc, localSsn, remotePc, remoteSsn,
                trState == null ? "Active" : trState, owner.ownerNodeId(), raName,
                owner.generation(), dialogId, correlationId, now);
        localMeta.put(dialogId, meta);
        replicateMeta(dialogId, meta, deferred);
        LOG.debug("[ra-jss7] dialog opened id={} otid={} owner={}", dialogId, localOtid, localNodeId);
    }

    /**
     * Activity on a dialog (every TC-CONTINUE and MAP event, in and out). Replicates only
     * what changed. The owner record holds nothing that changes while this node keeps the
     * dialog — its liveness is the dialog lease's job — so it is no longer rewritten here:
     * a refresh per event, plus the meta, was most of the ~13.5 replicated writes per USSD
     * dialog (lab, 2026-12-04). A takeover is still noticed, by reading the replicated
     * owner (a local read: the cache is replicated).
     */
    public void onDialogTouched(String dialogId, String trState, byte[] remoteOtid,
                                int remotePc, int remoteSsn) {
        if (dialogId == null || dialogId.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        RaDialogOwner owner = localOwners.get(dialogId);
        if (clusterCaches != null) {
            RaDialogOwner replicated = clusterCaches.getOwner(dialogId);
            if (owner == null) {
                owner = replicated;
            } else if (replicated != null && !localNodeId.equals(replicated.ownerNodeId())) {
                if (localOwners.remove(dialogId, owner)) {
                    LOG.warn("[ra-jss7] dialog {} no longer owned here (now {})",
                            dialogId, replicated.ownerNodeId());
                }
                owner = replicated;
            }
        }
        if (owner == null) {
            // First inbound Continue without prior open — claim locally.
            onDialogOpened(dialogId, parseOtid(dialogId), remoteOtid, remotePc, remoteSsn,
                    trState, null);
            return;
        }
        updateMeta(dialogId, owner, trState, remoteOtid, remotePc, remoteSsn, null, now);
    }

    /** Merge into the dialog's meta; replicate it only when the dialog state changed. */
    private void updateMeta(String dialogId, RaDialogOwner owner, String trState, byte[] remoteOtid,
                            int remotePc, int remoteSsn, String correlationId, long now) {
        TcapDialogMeta previous = localMeta.get(dialogId);
        long otid = previous != null ? previous.localOtid() : parseOtid(dialogId);
        byte[] remote = remoteOtid != null ? remoteOtid
                : (previous != null ? previous.remoteOtid() : null);
        int rpc = remotePc != 0 ? remotePc : (previous != null ? previous.remotePc() : 0);
        int rssn = remoteSsn != 0 ? remoteSsn : (previous != null ? previous.remoteSsn() : 0);
        String correlation = correlationId != null ? correlationId
                : (previous != null ? previous.correlationId() : null);
        TcapDialogMeta meta = new TcapDialogMeta(
                dialogId, otid, remote, localPc, localSsn, rpc, rssn,
                trState == null ? "Active" : trState, owner.ownerNodeId(), owner.raName(),
                owner.generation(), dialogId, correlation, now);
        if (meta.sameStateAs(previous)) {
            return;
        }
        localMeta.put(dialogId, meta);
        replicateMeta(dialogId, meta, this.changed);
    }

    private void replicateMeta(String dialogId, TcapDialogMeta meta, java.util.function.Consumer<String> deferred) {
        if (clusterCaches == null) {
            return;
        }
        if (deferred != null) {
            deferred.accept(dialogId);
        } else {
            clusterCaches.putMetaAsync(meta);
        }
    }

    private void onOwnerFirstWrite(String dialogId, RaDialogOwner mine, RaDialogOwner existing, Throwable error) {
        if (error != null) {
            LOG.warn("[ra-jss7] ownership of dialog {} not replicated: {}", dialogId, error.toString());
            return;
        }
        if (existing == null) {
            return;
        }
        if (!localNodeId.equals(existing.ownerNodeId())) {
            LOG.warn("[ra-jss7] dialog {} already owned by node={} — local claim lost",
                    dialogId, existing.ownerNodeId());
        }
        localOwners.replace(dialogId, mine, existing);
    }

    /** End / Abort / idle sweep — remove ownership and meta. */
    public void onDialogClosed(String dialogId) {
        if (dialogId == null || dialogId.isBlank()) {
            return;
        }
        localOwners.remove(dialogId);
        localMeta.remove(dialogId);
        if (clusterCaches != null && changed == null) {
            clusterCaches.removeDialogAsync(dialogId);
        }
        LOG.debug("[ra-jss7] dialog closed id={}", dialogId);
    }

    /** This node holds an owner record for the dialog in its own table. */
    public boolean tracksLocally(String dialogId) {
        return dialogId != null && localOwners.containsKey(dialogId);
    }

    public Optional<RaDialogOwner> lookupOwner(String dialogId) {
        if (dialogId == null || dialogId.isBlank()) {
            return Optional.empty();
        }
        RaDialogOwner local = localOwners.get(dialogId);
        if (local != null) {
            return Optional.of(local);
        }
        if (clusterCaches != null) {
            // ADR 0007 I — never cache a remote owner locally: it turns one read into
            // a permanent belief that survives the takeover.
            RaDialogOwner remote = clusterCaches.getOwner(dialogId);
            if (remote != null) {
                return Optional.of(remote);
            }
        }
        return Optional.empty();
    }

    public Optional<TcapDialogMeta> lookupMeta(String dialogId) {
        if (dialogId == null) {
            return Optional.empty();
        }
        TcapDialogMeta local = localMeta.get(dialogId);
        if (local != null) {
            return Optional.of(local);
        }
        if (clusterCaches != null) {
            TcapDialogMeta m = clusterCaches.metaCache().get(dialogId);
            return Optional.ofNullable(m);
        }
        return Optional.empty();
    }

    public void clearAll() {
        localOwners.clear();
        localMeta.clear();
    }

    private static long parseOtid(String dialogId) {
        try {
            return Long.parseLong(dialogId);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
