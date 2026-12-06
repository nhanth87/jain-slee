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
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * Reply envelope of the OA / ZNS / OAuth APIs: {@code {"error":0,"message":"Success","data":{…}}}.
 * {@code error != 0} is a failure whatever the HTTP status.
 */
public final class ZaloEnvelope {

    static final ObjectMapper JSON = new ObjectMapper();

    private ZaloEnvelope() {
    }

    /** Parsed root on {@code error == 0}; otherwise a {@link ZaloApiException} with Zalo's code. */
    public static JsonNode root(String method, ZaloTransport.Reply reply) throws ZaloApiException {
        JsonNode root;
        try {
            root = JSON.readTree(reply.body() == null || reply.body().isBlank() ? "{}" : reply.body());
        } catch (IOException e) {
            String s = reply.body();
            throw new ZaloApiException(method, reply.status(), "non-JSON reply (HTTP " + reply.status() + "): "
                    + (s.length() > 200 ? s.substring(0, 200) : s));
        }
        int code = root.path("error").asInt(reply.status() / 100 == 2 ? 0 : reply.status());
        if (code != 0) {
            String msg = root.path("message").asText(root.path("error_description").asText("HTTP " + reply.status()));
            throw new ZaloApiException(method, code, msg);
        }
        return root;
    }

    /** {@code data} of a successful reply (the root itself when there is none). */
    public static JsonNode data(String method, ZaloTransport.Reply reply) throws ZaloApiException {
        JsonNode root = root(method, reply);
        return root.has("data") ? root.get("data") : root;
    }
}
