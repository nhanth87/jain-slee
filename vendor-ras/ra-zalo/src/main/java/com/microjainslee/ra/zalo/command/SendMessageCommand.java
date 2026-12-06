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

import com.microjainslee.ra.zalo.ZaloBotApi;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * sendMessage. Text longer than 2000 characters is split ({@code TextChunker}) and sent as
 * consecutive messages; the result lists every {@code message_id}.
 *
 * @param reqId     correlation id
 * @param chatId    target chat ({@code chat.id} of an inbound message)
 * @param text      message text, any length &gt; 0
 * @param parseMode formatting, null = plain
 * @param reply     completion future, or null for event mode
 */
public record SendMessageCommand(String reqId, String chatId, String text, ZaloBotApi.ParseMode parseMode,
                                 CompletableFuture<SendResult> reply) implements ZaloCommand {

    public SendMessageCommand {
        Objects.requireNonNull(reqId, "reqId");
    }

    public static SendMessageCommand of(String reqId, String chatId, String text, CompletableFuture<SendResult> reply) {
        return new SendMessageCommand(reqId, chatId, text, ZaloBotApi.ParseMode.NONE, Objects.requireNonNull(reply));
    }
}
