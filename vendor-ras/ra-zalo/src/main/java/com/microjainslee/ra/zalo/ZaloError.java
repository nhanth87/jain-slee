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
 * Bot API error codes ({@code bot.zaloplatforms.com/docs/error-code}). The reply's
 * {@code description} carries the detail; this enum only classifies.
 */
public enum ZaloError {
    BAD_REQUEST(400, false),
    UNAUTHORIZED(401, false),
    SERVER_ERROR(403, true),
    NOT_FOUND(404, false),
    /** getUpdates saw no event within its timeout — not a failure. */
    NO_UPDATES(408, true),
    INVALID_CHAT_ID(410, false),
    /** The bot may not message this chat (it never messaged the bot, or left). */
    CHAT_NOT_ALLOWED(422, false),
    SENSITIVE_CONTENT(423, false),
    INVALID_IMAGE(424, false),
    INVALID_STICKER(425, false),
    TEST_WEBHOOK_LIMIT(426, false),
    INVALID_AUDIO(428, false),
    /** Monthly message quota used up. */
    QUOTA_EXCEEDED(429, false),
    INVALID_FILE_URL(431, false),
    UNSUPPORTED_FILE(432, false),
    FILE_TOO_LARGE(433, false),
    MAINTENANCE(503, true),
    /** Transport failure, malformed reply, or a code this enum does not know. */
    UNKNOWN(-1, true);

    private final int code;
    private final boolean transientError;

    ZaloError(int code, boolean transientError) {
        this.code = code;
        this.transientError = transientError;
    }

    public int code() {
        return code;
    }

    /** Worth retrying later (server side, maintenance, unknown); false = fix the request. */
    public boolean isTransient() {
        return transientError;
    }

    public static ZaloError of(int code) {
        for (ZaloError e : values()) {
            if (e.code == code) {
                return e;
            }
        }
        return UNKNOWN;
    }
}
