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

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One inbound message. {@code chatId} is where a reply goes ({@code chat.id}); in a private
 * chat it equals {@code fromId}.
 *
 * @param messageId   {@code message_id}
 * @param chatId      {@code chat.id}
 * @param chatType    {@code chat.chat_type}: {@code PRIVATE} or {@code GROUP} (beta)
 * @param fromId      {@code from.id}
 * @param fromName    {@code from.display_name}
 * @param fromIsBot   {@code from.is_bot}
 * @param text        {@code text}, empty for non-text messages
 * @param date        {@code date}, epoch ms
 * @param raw         the message object as received, for fields this record does not map
 */
public record ZaloMessage(String messageId, String chatId, String chatType, String fromId, String fromName,
                          boolean fromIsBot, String text, long date, JsonNode raw) {

    public boolean isGroup() {
        return "GROUP".equalsIgnoreCase(chatType);
    }

    static ZaloMessage parse(JsonNode m) {
        JsonNode chat = m.path("chat");
        JsonNode from = m.path("from");
        String fromId = from.path("id").asText("");
        String chatId = chat.path("id").asText("");
        return new ZaloMessage(m.path("message_id").asText(""), chatId.isEmpty() ? fromId : chatId,
                chat.path("chat_type").asText("PRIVATE"), fromId, from.path("display_name").asText(""),
                from.path("is_bot").asBoolean(false), m.path("text").asText(""), m.path("date").asLong(0L), m);
    }
}
