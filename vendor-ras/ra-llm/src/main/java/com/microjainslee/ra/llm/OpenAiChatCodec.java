/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;

/** JSON codec for the OpenAI-compatible {@code /chat/completions} dialect. */
public final class OpenAiChatCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Parsed response envelope. */
    public record Parsed(String content, String model, String finishReason, int promptTokens,
                         int completionTokens) {
    }

    private OpenAiChatCodec() {
    }

    public static String request(String model, List<ChatMessage> messages, double temperature, int maxTokens) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", model);
        body.put("temperature", temperature);
        if (maxTokens > 0) {
            body.put("max_tokens", maxTokens);
        }
        body.put("stream", false);
        ArrayNode arr = body.putArray("messages");
        for (ChatMessage m : messages) {
            arr.addObject().put("role", m.role()).put("content", m.content());
        }
        return body.toString();
    }

    public static Parsed response(String json) throws IOException {
        JsonNode root = MAPPER.readTree(json);
        if (root == null || !root.isObject()) {
            throw new IOException("response is not a JSON object");
        }
        JsonNode choice = root.path("choices").path(0);
        JsonNode content = choice.path("message").path("content");
        if (content.isMissingNode() || content.isNull()) {
            throw new IOException("no choices[0].message.content in response");
        }
        JsonNode usage = root.path("usage");
        return new Parsed(content.asText(), root.path("model").asText(""), choice.path("finish_reason").asText(""),
                usage.path("prompt_tokens").asInt(-1), usage.path("completion_tokens").asInt(-1));
    }
}
