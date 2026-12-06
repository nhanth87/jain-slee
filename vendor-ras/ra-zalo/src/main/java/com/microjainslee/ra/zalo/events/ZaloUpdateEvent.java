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
import com.microjainslee.ra.zalo.ZaloUpdate;

/**
 * Fired by {@code ra-zalo} for every inbound update (polling or webhook), on activity
 * {@code zalo:<chat.id>} — one activity per conversation, so an SBB can hold the dialogue.
 */
public record ZaloUpdateEvent(ZaloUpdate update) implements SleeEvent {

    /** Activity name used for {@code chatId}. */
    public static String activityName(String chatId) {
        return "zalo:" + chatId;
    }
}
