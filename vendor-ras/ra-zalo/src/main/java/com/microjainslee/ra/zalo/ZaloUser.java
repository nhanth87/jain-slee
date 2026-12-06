/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo;

/**
 * A named recipient from configuration ({@code zalo.user.<alias>.*}), so applications address
 * "chuyen-vien-thue" instead of a raw chat id.
 *
 * @param alias      configuration name, lower-case
 * @param account    account (RA) that reaches this user
 * @param channel    how: Bot chat, OA follower, or ZNS phone
 * @param id         Bot {@code chat.id}, OA {@code user_id}, or phone ({@code 84xxxxxxxxx}) for ZNS
 * @param name       display name, for logs and UIs
 * @param templateId default ZNS template for this user (ZNS only, may be empty)
 */
public record ZaloUser(String alias, String account, Channel channel, String id, String name, String templateId) {

    /** Delivery channel of a configured user. */
    public enum Channel {
        BOT,
        OA,
        ZNS
    }

    public ZaloUser {
        name = name == null || name.isBlank() ? alias : name;
        templateId = templateId == null ? "" : templateId.trim();
    }

    /** {@code id} with a ZNS phone masked — safe to log. */
    public String safeId() {
        return channel == Channel.ZNS ? VnPhone.mask(id) : id;
    }
}
