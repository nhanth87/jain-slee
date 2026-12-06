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

import com.microjainslee.api.OutboundCommand;

/** Every command {@code ra-zalo} accepts. Sealed so the endpoint's dispatch is exhaustive. */
public sealed interface ZaloCommand extends OutboundCommand
        permits SendMessageCommand, SendPhotoCommand, SendChatActionCommand, OaSendTextCommand, ZnsSendCommand,
        NotifyUserCommand {

    /** Correlation id; also the activity name of an event-mode reply. */
    String reqId();

    /** Target {@code chat_id}. */
    String chatId();

    /** Completion future, or null for event mode ({@code ZaloSendResultEvent}). */
    java.util.concurrent.CompletableFuture<SendResult> reply();
}
