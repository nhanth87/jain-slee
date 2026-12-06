/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.llm.command;

import com.microjainslee.ra.llm.ChatCompletionResult;
import com.microjainslee.ra.llm.ChatMessage;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Outbound command for {@code ra-llm}: one chat completion.
 *
 * <p>Two reply styles, pick per call:</p>
 * <ul>
 *   <li>{@code reply != null} — the RA completes the future (request/response SBBs that
 *       already run on a virtual thread and simply await it);</li>
 *   <li>{@code reply == null} — the RA fires a
 *       {@link com.microjainslee.ra.llm.events.ChatCompletionEvent} on activity
 *       {@code reqId} through its {@code RaBootstrapPort} (event-driven SBBs).</li>
 * </ul>
 *
 * @param reqId       correlation id (also the activity id in event mode)
 * @param messages    conversation, system message first
 * @param temperature per-call override, null = config default
 * @param maxTokens   per-call override, null = config default
 * @param reply       completion future, or null for event mode
 */
public record ChatCompletionCommand(String reqId, List<ChatMessage> messages, Double temperature,
                                    Integer maxTokens, CompletableFuture<ChatCompletionResult> reply)
        implements LlmCommand {

    public ChatCompletionCommand {
        Objects.requireNonNull(reqId, "reqId");
        messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
    }

    /** Future-reply command with config defaults. */
    public static ChatCompletionCommand of(String reqId, List<ChatMessage> messages,
                                           CompletableFuture<ChatCompletionResult> reply) {
        return new ChatCompletionCommand(reqId, messages, null, null, Objects.requireNonNull(reply, "reply"));
    }

    /** Event-mode command with config defaults. */
    public static ChatCompletionCommand fireAndEvent(String reqId, List<ChatMessage> messages) {
        return new ChatCompletionCommand(reqId, messages, null, null, null);
    }
}
