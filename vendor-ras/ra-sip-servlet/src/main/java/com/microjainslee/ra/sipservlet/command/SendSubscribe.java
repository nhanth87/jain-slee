/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.command;

import java.util.List;

/**
 * In-dialog SUBSCRIBE used to refresh or terminate an existing subscription (RFC 6665 §4.1.2.2,
 * §4.1.2.3). The dialog is the one recorded for {@code callId} by a previous SUBSCRIBE / NOTIFY
 * exchange; the RA reverses its From / To and targets the peer's Contact, so the Call-ID and both
 * tags stay those of the subscription.
 *
 * <p>{@code expires > 0} refreshes for that interval, {@code expires == 0} unsubscribes
 * (RFC 6665 §4.1.2.3). {@code eventType} ({@code reg}, RFC 3680 §4.1) and {@code acceptHeaders}
 * (RFC 6665 §3.1.3) are put in the Event / Accept header fields.
 */
public record SendSubscribe(
        String callId,
        String eventType,
        int expires,
        List<String> acceptHeaders
) implements SipOutboundCommand {

    public SendSubscribe {
        eventType = eventType == null ? "" : eventType.trim();
        expires = Math.max(0, expires);
        acceptHeaders = acceptHeaders == null ? List.of() : List.copyOf(acceptHeaders);
    }

    public SendSubscribe(String callId, String eventType, int expires) {
        this(callId, eventType, expires, List.of());
    }
}
