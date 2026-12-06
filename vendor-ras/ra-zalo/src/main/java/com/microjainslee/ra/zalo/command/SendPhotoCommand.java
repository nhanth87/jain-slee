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

/** sendPhoto by public HTTPS URL, optional caption. */
public record SendPhotoCommand(String reqId, String chatId, String photoUrl, String caption,
                               CompletableFuture<SendResult> reply) implements ZaloCommand {

    public SendPhotoCommand {
        Objects.requireNonNull(reqId, "reqId");
    }
}
