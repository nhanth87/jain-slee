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

/** A Bot API call answered {@code ok:false}, or could not be made at all. */
public final class ZaloApiException extends Exception {

    private final String method;
    private final int errorCode;
    private final String description;

    public ZaloApiException(String method, int errorCode, String description) {
        super(method + " failed: error_code=" + errorCode + " " + description);
        this.method = method;
        this.errorCode = errorCode;
        this.description = description == null ? "" : description;
    }

    public String method() {
        return method;
    }

    /** Zalo's {@code error_code} (or the HTTP status when the body had none; -1 = transport). */
    public int errorCode() {
        return errorCode;
    }

    public String description() {
        return description;
    }

    public ZaloError error() {
        return ZaloError.of(errorCode);
    }
}
