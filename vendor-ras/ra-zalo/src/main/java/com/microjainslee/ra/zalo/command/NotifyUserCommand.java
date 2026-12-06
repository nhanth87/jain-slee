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
 * Send to a configured user ({@code zalo.user.<alias>.*}) on whatever channel the configuration
 * says: Bot/OA users get {@code text} (split when long); ZNS users get the template
 * ({@code templateId}, or the user's {@code zns-template}) with {@code templateData}.
 * {@code chatId} is the user alias.
 */
public record NotifyUserCommand(String reqId, String chatId, String text, String templateId,
                                Map<String, String> templateData, String trackingId,
                                CompletableFuture<SendResult> reply) implements ZaloCommand {

    public NotifyUserCommand {
        Objects.requireNonNull(reqId, "reqId");
        templateData = templateData == null ? Map.of() : Map.copyOf(templateData);
    }

    /** Text to a Bot/OA user. */
    public static NotifyUserCommand text(String reqId, String user, String text, CompletableFuture<SendResult> reply) {
        return new NotifyUserCommand(reqId, user, text, null, Map.of(), null, reply);
    }
}
