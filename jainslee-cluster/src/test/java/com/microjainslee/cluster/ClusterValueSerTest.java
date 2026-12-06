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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;

import com.microjainslee.cluster.TcapDialogSnapshotPayload.PendingInvokeState;
import com.microjainslee.cluster.TcapDialogSnapshotPayload.PortableSccpAddress;

import org.junit.jupiter.api.Test;

/**
 * The per-dialog cluster values round-trip exactly through their compact serial form —
 * every field, nulls included: lease CAS compares the deserialized copy with equals().
 */
class ClusterValueSerTest {

    @Test
    void ownerLeaseAndMetaRoundTripEqual() throws Exception {
        RaDialogOwner owner = new RaDialogOwner("1000123", "ss7-1", "ra-jss7", 3L, 1_796_000_000_123L);
        RaDialogLease lease = new RaDialogLease("otid:1000123", "ss7-1", "ra-jss7", 2L,
                1_796_000_000_000L, 1_796_000_030_000L, 1_796_000_000_001L);
        TcapDialogMeta meta = new TcapDialogMeta("1000123", 1000123L, new byte[]{1, 2, 3, 4}, 2, 147, 1, 8,
                "Active", "ss7-1", "ra-jss7", 1L, "1000123", "ussd-42", 1_796_000_000_456L);
        TcapDialogMeta sparse = new TcapDialogMeta("7", 7L, null, 0, 0, 0, 0, null, "ss7-2", null, 0L,
                null, null, 0L);

        assertThat(roundTrip(owner)).isEqualTo(owner);
        assertThat(roundTrip(new RaDialogOwner("9", "ss7-2", null, 0L, 0L))).isEqualTo(
                new RaDialogOwner("9", "ss7-2", null, 0L, 0L));
        assertThat(roundTrip(lease)).isEqualTo(lease);
        assertThat(roundTrip(meta)).isEqualTo(meta);
        assertThat(((TcapDialogMeta) roundTrip(meta)).remoteOtid()).containsExactly(1, 2, 3, 4);
        assertThat(roundTrip(sparse)).isEqualTo(sparse);
    }

    @Test
    void aFullSnapshotRoundTripsEveryField() throws Exception {
        boolean[] taken = new boolean[256];
        taken[1] = true;
        taken[127] = true;
        taken[255] = true;
        TcapDialogSnapshotPayload snapshot = new TcapDialogSnapshotPayload("1000123", 1000123L,
                new byte[]{9, 8, 7, 6},
                new PortableSccpAddress("ROUTING_BASED_ON_GLOBAL_TITLE", 2, 147, "25190000001", 4, 0, 1, 1, 4, true),
                new PortableSccpAddress("ROUTING_BASED_ON_DPC_AND_SSN", 1, 8, null),
                "Active", new long[]{0, 4, 0, 0, 1, 0, 19, 2}, 60_000_000_000L, 0, 147, 1, 3, true, taken,
                1_796_000_000_789L, "toNode1-ASP", 1_796_000_060_000L,
                new PendingInvokeState[]{new PendingInvokeState(1, 1, 59L, 30_000L, 29_000L),
                        new PendingInvokeState(127, 4, null, 10_000L, 500L)},
                "ussd-42");

        TcapDialogSnapshotPayload copy = (TcapDialogSnapshotPayload) roundTrip(snapshot);

        assertThat(copy).isEqualTo(snapshot);
        assertThat(copy.invokeIdTaken()).containsExactly(taken);
        assertThat(copy.pendingInvokes()).containsExactly(snapshot.pendingInvokes());
        assertThat(copy.localAddress()).isEqualTo(snapshot.localAddress());
        assertThat(copy.remoteAddress()).isEqualTo(snapshot.remoteAddress());
        assertThat(copy.applicationContextOid()).containsExactly(0, 4, 0, 0, 1, 0, 19, 2);
        assertThat(copy.appCorrelationId()).isEqualTo("ussd-42");
        assertThat(copy.preferredAspName()).isEqualTo("toNode1-ASP");
        assertThat(copy.idleDeadlineEpochMs()).isEqualTo(1_796_000_060_000L);
        assertThat(copy.seqControl()).isEqualTo(3);
        assertThat(copy.dpSentInBegin()).isTrue();
    }

    @Test
    void aSparseSnapshotKeepsItsNulls() throws Exception {
        TcapDialogSnapshotPayload snapshot = new TcapDialogSnapshotPayload("5", 5L, null, null, null, null,
                null, 0L, 0, 0, 0, 0, false, null, 0L);

        TcapDialogSnapshotPayload copy = (TcapDialogSnapshotPayload) roundTrip(snapshot);

        assertThat(copy).isEqualTo(snapshot);
        assertThat(copy.remoteOtid()).isNull();
        assertThat(copy.invokeIdTaken()).isNull();
        assertThat(copy.pendingInvokes()).isNull();
        assertThat(copy.localAddress()).isNull();
    }

    @Test
    void theCompactFormIsMuchSmallerThanFieldByFieldSerialization() throws Exception {
        boolean[] taken = new boolean[256];
        TcapDialogSnapshotPayload snapshot = new TcapDialogSnapshotPayload("1000123", 1000123L,
                new byte[]{1, 2, 3, 4}, new PortableSccpAddress("ROUTING_BASED_ON_DPC_AND_SSN", 2, 147, null),
                new PortableSccpAddress("ROUTING_BASED_ON_DPC_AND_SSN", 1, 8, null), "Active",
                new long[]{0, 4, 0, 0, 1, 0, 19, 2}, 60_000_000_000L, 0, 147, 1, 0, false, taken, 0L);
        assertThat(serialize(snapshot).length).isLessThan(450);          // was 1,410 bytes
    }

    private static Object roundTrip(Object value) throws IOException, ClassNotFoundException {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(serialize(value)))) {
            return in.readObject();
        }
    }

    private static byte[] serialize(Object value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        return bytes.toByteArray();
    }
}
