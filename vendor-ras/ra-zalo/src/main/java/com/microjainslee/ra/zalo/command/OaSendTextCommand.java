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

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Official Account consultation text to a follower ({@code user_id}); long text is split.
 * {@code chatId} is the follower's OA {@code user_id}.
 */
public record OaSendTextCommand(String reqId, String chatId, String text, CompletableFuture<SendResult> reply)
        implements ZaloCommand {

    public OaSendTextCommand {
        Objects.requireNonNull(reqId, "reqId");
    }
}
