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

import java.io.Externalizable;
import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.io.Serial;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * One shared Profile row in the cluster cache. Immutable.
 *
 * <p>{@code writes} are the ids of the last writes, newest first. They are the identity of a
 * version: two rows are equal when the same write made them, whatever their fields hold, so a
 * compare-and-replace also works for values without a usable {@code equals} ({@code byte[]}).
 * They also answer "did my write happen?" after a timeout, which keeps {@code addToLong}
 * exactly-once.
 */
public final class ProfileRow implements Externalizable {

    @Serial
    private static final long serialVersionUID = 1L;
    private static final int REMEMBERED_WRITES = 8;

    private long stamp;
    private long[] writes;
    private HashMap<String, Object> fields;

    /** For deserialization only. */
    public ProfileRow() {
    }

    private ProfileRow(Map<String, Object> fields, long stamp, long[] writes) {
        this.fields = new HashMap<>(fields);
        this.stamp = stamp;
        this.writes = writes;
    }

    static ProfileRow first(Map<String, Object> fields, long stamp, long write) {
        return new ProfileRow(fields, stamp, new long[] {write});
    }

    ProfileRow next(Map<String, Object> newFields, long newStamp, long write) {
        long[] ids = new long[Math.min(writes.length + 1, REMEMBERED_WRITES)];
        ids[0] = write;
        System.arraycopy(writes, 0, ids, 1, ids.length - 1);
        return new ProfileRow(newFields, newStamp, ids);
    }

    boolean madeBy(long write) {
        for (long w : writes) {
            if (w == write) {
                return true;
            }
        }
        return false;
    }

    long latestWrite() {
        return writes[0];
    }

    long stamp() {
        return stamp;
    }

    Map<String, Object> fields() {
        return Collections.unmodifiableMap(fields);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ProfileRow other && stamp == other.stamp && writes[0] == other.writes[0];
    }

    @Override
    public int hashCode() {
        return Long.hashCode(writes[0]);
    }

    @Override
    public void writeExternal(ObjectOutput out) throws IOException {
        out.writeLong(stamp);
        out.writeByte(writes.length);
        for (long w : writes) {
            out.writeLong(w);
        }
        out.writeInt(fields.size());
        for (Map.Entry<String, Object> e : fields.entrySet()) {
            out.writeUTF(e.getKey());
            out.writeObject(e.getValue());
        }
    }

    @Override
    public void readExternal(ObjectInput in) throws IOException, ClassNotFoundException {
        stamp = in.readLong();
        writes = new long[in.readByte()];
        for (int i = 0; i < writes.length; i++) {
            writes[i] = in.readLong();
        }
        int size = in.readInt();
        fields = new HashMap<>();
        for (int i = 0; i < size; i++) {
            fields.put(in.readUTF(), in.readObject());
        }
    }

    @Override
    public String toString() {
        return "ProfileRow{stamp=" + stamp + ", writes=" + Arrays.toString(writes) + ", fields=" + fields.keySet() + '}';
    }
}
