/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.llm.events;

import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.llm.ChatCompletionResult;

/** Fired by {@code ra-llm} on activity {@code result.reqId()} for event-mode commands. */
public record ChatCompletionEvent(ChatCompletionResult result) implements SleeEvent {
}
