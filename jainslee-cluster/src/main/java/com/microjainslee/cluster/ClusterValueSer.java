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

import java.io.DataInput;
import java.io.DataOutput;
import java.io.Externalizable;
import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.io.Serial;

import com.microjainslee.cluster.TcapDialogSnapshotPayload.PendingInvokeState;
import com.microjainslee.cluster.TcapDialogSnapshotPayload.PortableSccpAddress;

/**
 * Compact serial form of the per-dialog cluster values ({@link RaDialogOwner},
 * {@link RaDialogLease}, {@link TcapDialogMeta}, {@link TcapDialogSnapshotPayload}) —
 * the serialization-proxy pattern: each value's {@code writeReplace} hands this proxy
 * to the stream and {@link #readResolve} rebuilds the immutable value.
 *
 * <p>Default Java serialization wrote every field reflectively with the descriptors of
 * each nested class: 201 / 267 / 399 / 1,410 bytes for a typical owner / lease / meta /
 * snapshot, written ~5.7 times per USSD dialog and replicated to every member (lab,
 * 2026-12-04: Java serialization 12–15% of a node's CPU at 500 TPS). The invoke-id table
 * alone (boolean[256]) is 256 bytes there and 32 here.
 *
 * <p>Not wire-compatible with the previous form: members of one cluster run the same
 * micro-jainslee build.
 */
final class ClusterValueSer implements Externalizable {

    @Serial
    private static final long serialVersionUID = 1L;

    private static final byte OWNER = 1;
    private static final byte LEASE = 2;
    private static final byte META = 3;
    private static final byte SNAPSHOT = 4;

    private Object value;

    /** For deserialization only. */
    public ClusterValueSer() {
    }

    ClusterValueSer(Object value) {
        this.value = value;
    }

    @Override
    public void writeExternal(ObjectOutput out) throws IOException {
        switch (value) {
            case RaDialogOwner o -> {
                out.writeByte(OWNER);
                out.writeUTF(o.dialogId());
                out.writeUTF(o.ownerNodeId());
                writeString(out, o.raName());
                out.writeLong(o.generation());
                out.writeLong(o.updatedAtEpochMs());
            }
            case RaDialogLease l -> {
                out.writeByte(LEASE);
                out.writeUTF(l.activityId());
                out.writeUTF(l.ownerNodeId());
                writeString(out, l.raName());
                out.writeLong(l.generation());
                out.writeLong(l.ownerBootEpochMs());
                out.writeLong(l.leaseExpiresAtEpochMs());
                out.writeLong(l.updatedAtEpochMs());
            }
            case TcapDialogMeta m -> {
                out.writeByte(META);
                out.writeUTF(m.dialogKey());
                out.writeLong(m.localOtid());
                writeBytes(out, m.remoteOtid());
                out.writeInt(m.localPc());
                out.writeInt(m.localSsn());
                out.writeInt(m.remotePc());
                out.writeInt(m.remoteSsn());
                writeString(out, m.trState());
                writeString(out, m.ownerNodeId());
                writeString(out, m.raName());
                out.writeLong(m.generation());
                writeString(out, m.activityName());
                writeString(out, m.correlationId());
                out.writeLong(m.updatedAtEpochMs());
            }
            case TcapDialogSnapshotPayload s -> {
                out.writeByte(SNAPSHOT);
                out.writeUTF(s.dialogKey());
                out.writeLong(s.localOtid());
                writeBytes(out, s.remoteOtid());
                writeAddress(out, s.localAddress());
                writeAddress(out, s.remoteAddress());
                writeString(out, s.trState());
                writeLongs(out, s.applicationContextOid());
                out.writeLong(s.idleDeadlineNanos());
                out.writeInt(s.networkId());
                out.writeInt(s.localSsn());
                out.writeInt(s.remotePc());
                out.writeInt(s.seqControl());
                out.writeBoolean(s.dpSentInBegin());
                writeBits(out, s.invokeIdTaken());
                out.writeLong(s.updatedAtEpochMs());
                writeString(out, s.preferredAspName());
                out.writeLong(s.idleDeadlineEpochMs());
                writeInvokes(out, s.pendingInvokes());
                writeString(out, s.appCorrelationId());
            }
            case null, default -> throw new IOException("not a cluster value: "
                    + (value == null ? "null" : value.getClass().getName()));
        }
    }

    @Override
    public void readExternal(ObjectInput in) throws IOException {
        byte type = in.readByte();
        value = switch (type) {
            case OWNER -> new RaDialogOwner(in.readUTF(), in.readUTF(), readString(in),
                    in.readLong(), in.readLong());
            case LEASE -> new RaDialogLease(in.readUTF(), in.readUTF(), readString(in),
                    in.readLong(), in.readLong(), in.readLong(), in.readLong());
            case META -> new TcapDialogMeta(in.readUTF(), in.readLong(), readBytes(in),
                    in.readInt(), in.readInt(), in.readInt(), in.readInt(), readString(in),
                    readString(in), readString(in), in.readLong(), readString(in), readString(in),
                    in.readLong());
            case SNAPSHOT -> new TcapDialogSnapshotPayload(in.readUTF(), in.readLong(), readBytes(in),
                    readAddress(in), readAddress(in), readString(in), readLongs(in), in.readLong(),
                    in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readBoolean(),
                    readBits(in), in.readLong(), readString(in), in.readLong(), readInvokes(in),
                    readString(in));
            default -> throw new InvalidObjectException("unknown cluster value type " + type);
        };
    }

    @Serial
    private Object readResolve() {
        return value;
    }

    // ── field codecs ─────────────────────────────────────────────────────────

    private static void writeString(DataOutput out, String s) throws IOException {
        out.writeBoolean(s != null);
        if (s != null) {
            out.writeUTF(s);
        }
    }

    private static String readString(DataInput in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static void writeBytes(DataOutput out, byte[] b) throws IOException {
        out.writeInt(b == null ? -1 : b.length);
        if (b != null) {
            out.write(b);
        }
    }

    private static byte[] readBytes(DataInput in) throws IOException {
        int n = in.readInt();
        if (n < 0) {
            return null;
        }
        byte[] b = new byte[n];
        in.readFully(b);
        return b;
    }

    private static void writeLongs(DataOutput out, long[] v) throws IOException {
        out.writeInt(v == null ? -1 : v.length);
        if (v != null) {
            for (long x : v) {
                out.writeLong(x);
            }
        }
    }

    private static long[] readLongs(DataInput in) throws IOException {
        int n = in.readInt();
        if (n < 0) {
            return null;
        }
        long[] v = new long[n];
        for (int i = 0; i < n; i++) {
            v[i] = in.readLong();
        }
        return v;
    }

    /** A boolean array as its length and a bitmap: the 256-entry invoke-id table is 32 bytes. */
    private static void writeBits(DataOutput out, boolean[] bits) throws IOException {
        out.writeInt(bits == null ? -1 : bits.length);
        if (bits == null) {
            return;
        }
        for (int i = 0; i < bits.length; i += 8) {
            int b = 0;
            for (int j = 0; j < 8 && i + j < bits.length; j++) {
                if (bits[i + j]) {
                    b |= 1 << j;
                }
            }
            out.writeByte(b);
        }
    }

    private static boolean[] readBits(DataInput in) throws IOException {
        int n = in.readInt();
        if (n < 0) {
            return null;
        }
        boolean[] bits = new boolean[n];
        for (int i = 0; i < n; i += 8) {
            int b = in.readUnsignedByte();
            for (int j = 0; j < 8 && i + j < n; j++) {
                bits[i + j] = (b & (1 << j)) != 0;
            }
        }
        return bits;
    }

    private static void writeAddress(DataOutput out, PortableSccpAddress a) throws IOException {
        out.writeBoolean(a != null);
        if (a == null) {
            return;
        }
        writeString(out, a.routingIndicator());
        out.writeInt(a.pointCode());
        out.writeInt(a.subsystemNumber());
        writeString(out, a.globalTitleDigits());
        out.writeInt(a.gtIndicator());
        out.writeInt(a.translationType());
        out.writeInt(a.numberingPlan());
        out.writeInt(a.encodingSchemeCode());
        out.writeInt(a.natureOfAddress());
        out.writeBoolean(a.translated());
    }

    private static PortableSccpAddress readAddress(DataInput in) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        return new PortableSccpAddress(readString(in), in.readInt(), in.readInt(), readString(in),
                in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readBoolean());
    }

    private static void writeInvokes(DataOutput out, PendingInvokeState[] invokes) throws IOException {
        out.writeInt(invokes == null ? -1 : invokes.length);
        if (invokes == null) {
            return;
        }
        for (PendingInvokeState p : invokes) {
            out.writeInt(p.invokeId());
            out.writeInt(p.invokeClass());
            out.writeBoolean(p.localOperationCode() != null);
            if (p.localOperationCode() != null) {
                out.writeLong(p.localOperationCode());
            }
            out.writeLong(p.invokeTimeoutMs());
            out.writeLong(p.remainingMillis());
        }
    }

    private static PendingInvokeState[] readInvokes(DataInput in) throws IOException {
        int n = in.readInt();
        if (n < 0) {
            return null;
        }
        PendingInvokeState[] invokes = new PendingInvokeState[n];
        for (int i = 0; i < n; i++) {
            int invokeId = in.readInt();
            int invokeClass = in.readInt();
            Long op = in.readBoolean() ? in.readLong() : null;
            invokes[i] = new PendingInvokeState(invokeId, invokeClass, op, in.readLong(), in.readLong());
        }
        return invokes;
    }
}
