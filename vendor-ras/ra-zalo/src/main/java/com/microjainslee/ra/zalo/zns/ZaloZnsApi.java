/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo.zns;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microjainslee.ra.zalo.VnPhone;
import com.microjainslee.ra.zalo.ZaloApiException;
import com.microjainslee.ra.zalo.oa.OaSession;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Zalo Notification Service ({@code business.openapi.zalo.me}): approved template messages to a
 * Vietnamese phone number that uses Zalo, with no prior chat needed — the channel for OTPs,
 * appointment and case-status notices in Vietnam. Billed per delivered message from the OA's
 * ZNS balance; {@link com.microjainslee.ra.zalo.oa.ZaloOaConfig#znsDevelopment()} sends in
 * development mode (OA admins only).
 */
public final class ZaloZnsApi {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final OaSession session;

    public ZaloZnsApi(OaSession session) {
        this.session = session;
    }

    /**
     * {@code POST /message/template}. Template values are sent as strings (Zalo rejects other
     * types). Returns {@code data} ({@code msg_id}, {@code sent_time}, {@code quota}).
     *
     * @param phone      any common VN mobile format; normalised to {@code 84xxxxxxxxx}
     * @param trackingId caller's id for this send (echoed in ZNS webhooks), e.g. the case number
     */
    public JsonNode sendTemplate(String phone, String templateId, Map<String, String> templateData, String trackingId)
            throws ZaloApiException {
        String p = VnPhone.normalize(phone).orElseThrow(
                () -> new ZaloApiException("zns/template", -225, "not a Vietnamese mobile number"));
        if (templateId == null || templateId.isBlank()) {
            throw new ZaloApiException("zns/template", -201, "missing template_id");
        }
        ObjectNode body = JSON.createObjectNode().put("phone", p).put("template_id", templateId);
        ObjectNode data = body.putObject("template_data");
        if (templateData != null) {
            templateData.forEach((k, v) -> data.put(k, v == null ? "" : v));
        }
        if (trackingId != null && !trackingId.isBlank()) {
            body.put("tracking_id", trackingId);
        }
        if (session.config().znsDevelopment()) {
            body.put("mode", "development");
        }
        return session.call("zns/template", base() + "/message/template", body.toString()).path("data");
    }

    /** {@code GET /message/quota}: daily and promotion quotas left. */
    public JsonNode quota() throws ZaloApiException {
        return session.call("zns/quota", base() + "/message/quota", null).path("data");
    }

    /** {@code GET /template/info/v2}: template fields, params and status (ENABLE, PENDING_REVIEW, …). */
    public JsonNode templateInfo(String templateId) throws ZaloApiException {
        return session.call("zns/template-info", base() + "/template/info/v2?template_id=" + enc(templateId), null)
                .path("data");
    }

    /** {@code GET /template/all}; {@code status} 1 ENABLE, 2 PENDING_REVIEW, 3 REJECT, 4 DISABLE, 0 = all. */
    public JsonNode templates(int offset, int limit, int status) throws ZaloApiException {
        String q = "?offset=" + Math.max(0, offset) + "&limit=" + Math.min(100, Math.max(1, limit))
                + (status > 0 ? "&status=" + status : "");
        return session.call("zns/templates", base() + "/template/all" + q, null).path("data");
    }

    /** {@code GET /message/status}: -1 unknown, 0 sent to Zalo, 1 delivered to the phone. */
    public JsonNode status(String msgId) throws ZaloApiException {
        return session.call("zns/status", base() + "/message/status?message_id=" + enc(msgId), null).path("data");
    }

    private String base() {
        return session.config().businessBaseUrl();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
