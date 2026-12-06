/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo.command;

import java.util.List;

/**
 * Outcome of one {@link ZaloCommand}; delivered exactly once, never exceptionally.
 *
 * @param reqId      correlation id
 * @param status     outcome class
 * @param messageIds {@code message_id} of every message sent (several when text was split)
 * @param errorCode  Zalo {@code error_code} (-1 transport, 0 none)
 * @param error      Zalo {@code description} or the local reason
 * @param tookMs     wall time
 */
public record SendResult(String reqId, Status status, List<String> messageIds, int errorCode, String error,
                         long tookMs) {

    public enum Status {
        /** Every part was accepted by Zalo. */
        OK,
        /** No bot token configured. */
        NOT_CONFIGURED,
        /** RA inactive or concurrency cap reached; nothing was sent. */
        UNAVAILABLE,
        /** Zalo refused the request (bad chat_id, not allowed, quota, content) — fix, do not retry. */
        REJECTED,
        /** Transport failure, timeout or Zalo-side fault — may be retried later. */
        ERROR
    }

    public SendResult {
        messageIds = messageIds == null ? List.of() : List.copyOf(messageIds);
        error = error == null ? "" : error;
    }

    public boolean ok() {
        return status == Status.OK;
    }

    public static SendResult failure(String reqId, Status status, int errorCode, String error, long tookMs) {
        return new SendResult(reqId, status, List.of(), errorCode, error, tookMs);
    }
}
