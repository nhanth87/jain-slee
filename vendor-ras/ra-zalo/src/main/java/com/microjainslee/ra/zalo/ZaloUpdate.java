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

import java.util.ArrayList;
import java.util.List;

/**
 * One inbound event, from getUpdates or a webhook call (same shape for both).
 *
 * @param eventName {@code event_name}, e.g. {@code message.text.received}
 * @param message   the message the event carries
 */
public record ZaloUpdate(String eventName, ZaloMessage message) {

    public static final String TEXT = "message.text.received";
    public static final String IMAGE = "message.image.received";
    public static final String STICKER = "message.sticker.received";
    public static final String VOICE = "message.voice.received";
    public static final String FILE = "message.file.received";
    public static final String LINK = "message.link.received";
    public static final String UNSUPPORTED = "message.unsupported.received";

    public boolean isText() {
        return TEXT.equals(eventName);
    }

    /**
     * Every update in a payload. Accepts the {@code {"ok":true,"result":…}} envelope or a bare
     * event, and a result that is one event or an array of them; events without a message are
     * skipped.
     */
    static List<ZaloUpdate> parseAll(JsonNode payload) {
        JsonNode body = payload.has("result") ? payload.get("result") : payload;
        List<ZaloUpdate> out = new ArrayList<>();
        if (body == null || body.isNull()) {
            return out;
        }
        if (body.isArray()) {
            body.forEach(n -> one(n, out));
        } else {
            one(body, out);
        }
        return out;
    }

    private static void one(JsonNode n, List<ZaloUpdate> out) {
        JsonNode m = n.path("message");
        if (m.isObject()) {
            out.add(new ZaloUpdate(n.path("event_name").asText(""), ZaloMessage.parse(m)));
        }
    }
}
