/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo.events;

import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.zalo.command.SendResult;

/** Fired on activity {@code result.reqId()} for event-mode commands (reply future null). */
public record ZaloSendResultEvent(SendResult result) implements SleeEvent {
}
