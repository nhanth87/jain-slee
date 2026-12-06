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

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * ZNS template message to a Vietnamese phone number. {@code chatId} is the phone number as
 * typed ({@code 0912…}, {@code +84…}); the RA normalises it. The result's message id is ZNS
 * {@code msg_id}.
 */
public record ZnsSendCommand(String reqId, String chatId, String templateId, Map<String, String> templateData,
                             String trackingId, CompletableFuture<SendResult> reply) implements ZaloCommand {

    public ZnsSendCommand {
        Objects.requireNonNull(reqId, "reqId");
        templateData = templateData == null ? Map.of() : Map.copyOf(templateData);
    }
}
