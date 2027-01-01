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
import java.util.Objects;

/**
 * ISPN fence for one SCTP local {@code ip:port} in an n-n RA cluster.
 *
 * <p>Each live RA node claims exactly one endpoint at steady state. When a
 * peer leaves the Infinispan view, a survivor may CAS-claim the orphaned
 * endpoint (VIP / migrate bind) with a bumped {@link #generation()}.
 */
public final class SctpEndpointLease implements Serializable {

    private static final long serialVersionUID = 1L;

    private final String endpointKey;
    private final String ownerNodeId;
    private final long generation;
    private final long updatedAtEpochMs;
    private final String homeNodeId;
    private final String ownerMemberId;
    private final String returnMemberId;
    private final long revision;

    public SctpEndpointLease(
            String endpointKey,
            String ownerNodeId,
            long generation,
            long updatedAtEpochMs) {
        this(endpointKey, ownerNodeId, generation, updatedAtEpochMs, ownerNodeId, null, null, 0);
    }

    private SctpEndpointLease(String endpointKey, String ownerNodeId, long generation, long updatedAtEpochMs,
            String homeNodeId, String ownerMemberId, String returnMemberId, long revision) {
        this.endpointKey = Objects.requireNonNull(endpointKey, "endpointKey");
        this.ownerNodeId = Objects.requireNonNull(ownerNodeId, "ownerNodeId");
        this.generation = generation;
        this.updatedAtEpochMs = updatedAtEpochMs;
        this.homeNodeId = homeNodeId;
        this.ownerMemberId = ownerMemberId;
        this.returnMemberId = returnMemberId;
        this.revision = revision;
    }

    public String endpointKey() {
        return endpointKey;
    }

    public String ownerNodeId() {
        return ownerNodeId;
    }

    public long generation() {
        return generation;
    }

    public long updatedAtEpochMs() {
        return updatedAtEpochMs;
    }

    public SctpEndpointLease withOwner(String newOwnerNodeId, long newGeneration, long updatedAtEpochMs) {
        return new SctpEndpointLease(endpointKey, newOwnerNodeId, newGeneration, updatedAtEpochMs,
                homeNodeId(), null, null, 0);
    }

    public static SctpEndpointLease firstClaim(String endpoint, String node, String member, long now) {
        return new SctpEndpointLease(endpoint, node, 0, now, node, member, null, 0);
    }

    public String homeNodeId() { return homeNodeId == null ? ownerNodeId : homeNodeId; }
    public String ownerMemberId() { return ownerMemberId; }
    public String returnMemberId() { return returnMemberId; }
    public long revision() { return revision; }
    public boolean released() { return "".equals(ownerMemberId); }

    public SctpEndpointLease requestReturn(String member) {
        return new SctpEndpointLease(endpointKey, ownerNodeId, generation, updatedAtEpochMs,
                homeNodeId(), ownerMemberId, member, Math.incrementExact(revision));
    }

    public SctpEndpointLease transferTo(String node, String member, long now) {
        return new SctpEndpointLease(endpointKey, node, Math.incrementExact(generation), now,
                homeNodeId(), member, null, 0);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof SctpEndpointLease that)) {
            return false;
        }
        return generation == that.generation
                && updatedAtEpochMs == that.updatedAtEpochMs
                && revision == that.revision
                && endpointKey.equals(that.endpointKey)
                && ownerNodeId.equals(that.ownerNodeId)
                && homeNodeId().equals(that.homeNodeId())
                && Objects.equals(ownerMemberId, that.ownerMemberId)
                && Objects.equals(returnMemberId, that.returnMemberId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(endpointKey, ownerNodeId, generation, updatedAtEpochMs, homeNodeId(),
                ownerMemberId, returnMemberId, revision);
    }

    @Override
    public String toString() {
        return "SctpEndpointLease[endpoint=" + endpointKey
                + ", ownerNodeId=" + ownerNodeId
                + ", generation=" + generation
                + ']';
    }
}
