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
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;

/**
 * Blocking client of the official Zalo Bot API — every method of
 * {@code bot.zaloplatforms.com/docs}, same names and parameters as the community SDKs
 * (zalo-bot-js {@code Bot}, go-zalo-bot-api). Call it from a virtual thread; the RA does.
 *
 * <pre>
 * POST https://bot-api.zaloplatforms.com/bot&lt;TOKEN&gt;/&lt;method&gt;   JSON in
 *   ← {"ok":true,"result":…}  |  {"ok":false,"error_code":N,"description":"…"}
 * </pre>
 *
 * Every failure is a {@link ZaloApiException} carrying Zalo's own {@code error_code} and
 * {@code description}; the token never appears in a message.
 */
public final class ZaloBotApi {

    /** sendMessage formatting. */
    public enum ParseMode {
        NONE,
        MARKDOWN,
        HTML
    }

    /** sendChatAction actions (only {@code typing} is live on Zalo today). */
    public static final String ACTION_TYPING = "typing";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ZaloConfig config;
    private final ZaloTransport transport;

    public ZaloBotApi(ZaloConfig config, ZaloTransport transport) {
        this.config = config;
        this.transport = transport;
    }

    public ZaloBotApi(ZaloConfig config) {
        this(config, ZaloTransport.jdk(Duration.ofSeconds(10)));
    }

    // ---- bot ----

    /** {@code getMe}: proves the token; result has {@code id}, {@code account_name}, {@code account_type}. */
    public JsonNode getMe() throws ZaloApiException {
        return call("getMe", JSON.createObjectNode(), config.timeout());
    }

    // ---- inbound ----

    /**
     * {@code getUpdates} long poll. An empty wait (Zalo error 408) is an empty list, not an error.
     * Does not work while a webhook is set — call {@link #deleteWebhook()} first.
     */
    public List<ZaloUpdate> getUpdates(int timeoutSeconds) throws ZaloApiException {
        ObjectNode body = JSON.createObjectNode().put("timeout", String.valueOf(timeoutSeconds));
        try {
            JsonNode result = call("getUpdates", body, Duration.ofSeconds(timeoutSeconds + 10L));
            return ZaloUpdate.parseAll(JSON.createObjectNode().set("result", result));
        } catch (ZaloApiException e) {
            if (e.error() == ZaloError.NO_UPDATES) {
                return List.of();
            }
            throw e;
        }
    }

    /** {@code setWebhook}: public HTTPS URL + secret echoed in {@code X-Bot-Api-Secret-Token}. */
    public JsonNode setWebhook(String url, String secretToken) throws ZaloApiException {
        if (secretToken == null || secretToken.length() < 8 || secretToken.length() > 256) {
            throw new ZaloApiException("setWebhook", 400, "secret_token must be 8..256 characters");
        }
        return call("setWebhook", JSON.createObjectNode().put("url", url).put("secret_token", secretToken),
                config.timeout());
    }

    public JsonNode deleteWebhook() throws ZaloApiException {
        return call("deleteWebhook", JSON.createObjectNode(), config.timeout());
    }

    public JsonNode getWebhookInfo() throws ZaloApiException {
        return call("getWebhookInfo", JSON.createObjectNode(), config.timeout());
    }

    // ---- outbound ----

    /** {@code sendMessage}, 1–2000 characters; result has {@code message_id}, {@code date}. */
    public JsonNode sendMessage(String chatId, String text, ParseMode parseMode, String replyToMessageId)
            throws ZaloApiException {
        if (text == null || text.isEmpty() || text.length() > TextChunker.MAX_TEXT) {
            throw new ZaloApiException("sendMessage", 400, "text must be 1.." + TextChunker.MAX_TEXT + " characters");
        }
        ObjectNode body = JSON.createObjectNode().put("chat_id", require(chatId, "sendMessage")).put("text", text);
        if (parseMode != null && parseMode != ParseMode.NONE) {
            body.put("parse_mode", parseMode.name().toLowerCase(java.util.Locale.ROOT));
        }
        if (replyToMessageId != null && !replyToMessageId.isBlank()) {
            body.put("reply_to_message_id", replyToMessageId);
        }
        return call("sendMessage", body, config.timeout());
    }

    public JsonNode sendMessage(String chatId, String text) throws ZaloApiException {
        return sendMessage(chatId, text, ParseMode.NONE, null);
    }

    /** {@code sendPhoto} by public HTTPS URL (JPEG/PNG/WebP, ≤ 2 MB by URL). */
    public JsonNode sendPhoto(String chatId, String photoUrl, String caption) throws ZaloApiException {
        ObjectNode body = JSON.createObjectNode().put("chat_id", require(chatId, "sendPhoto"))
                .put("photo", require(photoUrl, "sendPhoto"));
        if (caption != null && !caption.isBlank()) {
            body.put("caption", caption.length() > TextChunker.MAX_TEXT
                    ? caption.substring(0, TextChunker.MAX_TEXT) : caption);
        }
        return call("sendPhoto", body, config.timeout());
    }

    /** {@code sendSticker}, id from stickers.zaloapp.com. */
    public JsonNode sendSticker(String chatId, String stickerId) throws ZaloApiException {
        return call("sendSticker", JSON.createObjectNode().put("chat_id", require(chatId, "sendSticker"))
                .put("sticker", require(stickerId, "sendSticker")), config.timeout());
    }

    /** {@code sendChatAction}, e.g. {@link #ACTION_TYPING}. */
    public JsonNode sendChatAction(String chatId, String action) throws ZaloApiException {
        return call("sendChatAction", JSON.createObjectNode().put("chat_id", require(chatId, "sendChatAction"))
                .put("action", action == null ? ACTION_TYPING : action), config.timeout());
    }

    // ---- plumbing ----

    private static String require(String v, String method) throws ZaloApiException {
        if (v == null || v.isBlank()) {
            throw new ZaloApiException(method, 400, "missing required parameter");
        }
        return v;
    }

    private JsonNode call(String method, ObjectNode body, Duration timeout) throws ZaloApiException {
        if (!config.configured()) {
            throw new ZaloApiException(method, 401, "no bot token configured");
        }
        ZaloTransport.Reply reply;
        try {
            reply = transport.post(config, method, JSON.writeValueAsString(body), timeout);
        } catch (HttpTimeoutException e) {
            throw new ZaloApiException(method, -1, "timeout after " + timeout.toMillis() + " ms");
        } catch (IOException e) {
            throw new ZaloApiException(method, -1, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ZaloApiException(method, -1, "interrupted");
        }
        JsonNode root;
        try {
            root = JSON.readTree(reply.body() == null || reply.body().isBlank() ? "{}" : reply.body());
        } catch (IOException e) {
            String s = reply.body();
            throw new ZaloApiException(method, reply.status(), "non-JSON reply (HTTP " + reply.status() + "): "
                    + (s.length() > 200 ? s.substring(0, 200) : s));
        }
        if (root.path("ok").asBoolean(false)) {
            return root.path("result");
        }
        int code = root.path("error_code").asInt(reply.status() / 100 == 2 ? -1 : reply.status());
        throw new ZaloApiException(method, code, root.path("description").asText("HTTP " + reply.status()));
    }

    public ZaloConfig config() {
        return config;
    }
}
