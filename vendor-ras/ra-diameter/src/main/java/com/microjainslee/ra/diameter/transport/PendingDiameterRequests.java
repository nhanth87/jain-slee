/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.diameter.transport;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Outbound Diameter transactions for the Corsac event boundary.
 * RFC 6733 §6.2.1 (text lines 4497-4501) correlates answers by pending
 * Hop-by-Hop-Identifier on the connection; the link id identifies that peer.
 */
final class PendingDiameterRequests {
    private static final int MAX_PENDING = 65_536;

    enum Match { MATCHED, UNKNOWN, EXPIRED, MISMATCHED }

    private record Key(String peer, long hopByHop) {}

    private record Request(long applicationId, int commandCode, String sessionId, long expiresAtNanos) {}

    private final Map<Key, Request> pending = new LinkedHashMap<>();
    private final long timeoutNanos;

    PendingDiameterRequests(long timeoutMillis) {
        timeoutNanos = timeoutMillis <= 0 ? 0 : TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    }

    synchronized boolean remember(String peer, long hopByHop, long applicationId, int commandCode,
                                  String sessionId, long nowNanos) {
        if (peer == null || peer.isBlank()) {
            return false;
        }
        purgeExpired(nowNanos);
        Key key = new Key(peer, hopByHop & 0xffff_ffffL);
        if (pending.containsKey(key)) {
            return false;
        }
        if (pending.size() >= MAX_PENDING) {
            return false;
        }
        long expiry = timeoutNanos == 0 ? Long.MAX_VALUE : nowNanos + timeoutNanos;
        pending.put(key, new Request(applicationId, commandCode, sessionId == null ? "" : sessionId, expiry));
        return true;
    }

    synchronized Match match(String peer, Long hopByHop, long applicationId, int commandCode,
                             String sessionId, long nowNanos) {
        if (peer == null || peer.isBlank() || hopByHop == null) {
            return Match.UNKNOWN;
        }
        Key key = new Key(peer, hopByHop & 0xffff_ffffL);
        Request request = pending.get(key);
        if (request == null) {
            return Match.UNKNOWN;
        }
        if (request.expiresAtNanos() != Long.MAX_VALUE && nowNanos - request.expiresAtNanos() >= 0) {
            pending.remove(key);
            return Match.EXPIRED;
        }
        if (request.applicationId() != applicationId || request.commandCode() != commandCode
                || !Objects.equals(request.sessionId(), sessionId == null ? "" : sessionId)) {
            return Match.MISMATCHED;
        }
        pending.remove(key);
        return Match.MATCHED;
    }

    synchronized void forget(String peer, long hopByHop) {
        if (peer != null) {
            pending.remove(new Key(peer, hopByHop & 0xffff_ffffL));
        }
    }

    synchronized void clear() {
        pending.clear();
    }

    private void purgeExpired(long nowNanos) {
        if (timeoutNanos == 0) {
            return;
        }
        Iterator<Request> requests = pending.values().iterator();
        while (requests.hasNext()) {
            Request request = requests.next();
            if (nowNanos - request.expiresAtNanos() >= 0) {
                requests.remove();
            }
        }
    }
}
