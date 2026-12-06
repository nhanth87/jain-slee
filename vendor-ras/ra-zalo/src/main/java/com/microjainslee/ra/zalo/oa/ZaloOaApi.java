/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo.oa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microjainslee.ra.zalo.TextChunker;
import com.microjainslee.ra.zalo.ZaloApiException;

/**
 * Zalo Official Account message API v3 ({@code openapi.zalo.me}).
 *
 * <ul>
 *   <li><b>Consultation ({@code /v3.0/oa/message/cs})</b> — reply to a follower; free inside the
 *       48 h after the user's last interaction, then counted against the OA's paid quota.</li>
 *   <li><b>Promotion ({@code /v3.0/oa/message/promotion})</b> — Zalo only accepts these
 *       08:00–22:00 and at most one per user per day; checked by Zalo, not here.</li>
 * </ul>
 * Recipients are {@code user_id}s of the OA's followers (from OA webhooks), not phone numbers —
 * use ZNS to reach a phone number.
 */
public final class ZaloOaApi {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final OaSession session;

    public ZaloOaApi(OaSession session) {
        this.session = session;
    }

    /** Consultation text, 1–2000 characters. Returns {@code data} ({@code message_id}, {@code quota}, …). */
    public JsonNode sendConsultationText(String userId, String text, String quoteMessageId) throws ZaloApiException {
        if (userId == null || userId.isBlank()) {
            throw new ZaloApiException("oa/cs", -201, "missing user_id");
        }
        if (text == null || text.isEmpty() || text.length() > TextChunker.MAX_TEXT) {
            throw new ZaloApiException("oa/cs", -201, "text must be 1.." + TextChunker.MAX_TEXT + " characters");
        }
        ObjectNode message = JSON.createObjectNode().put("text", text);
        if (quoteMessageId != null && !quoteMessageId.isBlank()) {
            message.put("quote_message_id", quoteMessageId);
        }
        return post("oa/cs", "/v3.0/oa/message/cs", userId, message);
    }

    /** Promotion message with a prepared {@code message} object (template attachment). */
    public JsonNode sendPromotion(String userId, ObjectNode message) throws ZaloApiException {
        return post("oa/promotion", "/v3.0/oa/message/promotion", userId, message);
    }

    private JsonNode post(String method, String path, String userId, ObjectNode message) throws ZaloApiException {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("recipient").put("user_id", userId);
        body.set("message", message);
        JsonNode root = session.call(method, session.config().openApiBaseUrl() + path, body.toString());
        return root.path("data");
    }

    public OaSession session() {
        return session;
    }
}
