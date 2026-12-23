/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.command;

/**
 * In-dialog NOTIFY (RFC 6665 §3.2, §4.2.2) sent by the notifier on the subscription dialog that an
 * inbound SUBSCRIBE created. The RA derives From / To tags, Request-URI (the subscriber's Contact)
 * and CSeq from that dialog, exactly as RFC 3261 §12.2.1.1 requires.
 *
 * <p>{@code subscriptionState} is the full Subscription-State header value, e.g.
 * {@code active;expires=600} or {@code terminated;reason=timeout} (RFC 6665 §4.2.2: every NOTIFY
 * carries it; {@code active} / {@code pending} also carry {@code expires}). {@code eventType} is the
 * package name ({@code reg}, RFC 3680 §4.1) and {@code contentType} / {@code body} the package
 * document ({@code application/reginfo+xml}, RFC 3680 §4.5).
 */
public record SendNotify(
        String callId,
        String eventType,
        String subscriptionState,
        String contentType,
        String body
) implements SipOutboundCommand {

    public SendNotify {
        eventType = eventType == null ? "" : eventType.trim();
        subscriptionState = subscriptionState == null ? "" : subscriptionState.trim();
        contentType = contentType == null ? "" : contentType.trim();
        body = body == null ? "" : body;
    }

    /** Body-less NOTIFY (neutral state), e.g. {@code terminated;reason=noresource}. */
    public SendNotify(String callId, String eventType, String subscriptionState) {
        this(callId, eventType, subscriptionState, "", "");
    }
}
