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

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Vietnamese mobile numbers in the form ZNS expects: {@code 84} + 9 digits, no {@code +}.
 * Accepts what people type — {@code 0912 345 678}, {@code 0912.345.678}, {@code +84 912345678},
 * {@code 84912345678} — and rejects landlines and anything that is not a 10-digit mobile
 * (prefixes 03, 05, 07, 08, 09 since the 2018 renumbering).
 */
public final class VnPhone {

    private static final Pattern MOBILE = Pattern.compile("^84[35789]\\d{8}$");

    private VnPhone() {
    }

    /** {@code 84xxxxxxxxx}, or empty when the input is not a Vietnamese mobile number. */
    public static Optional<String> normalize(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String d = raw.strip().replaceAll("[\\s.\\-()]", "");
        if (d.startsWith("+")) {
            d = d.substring(1);
        }
        if (d.startsWith("0084")) {
            d = d.substring(2);
        }
        if (d.startsWith("0")) {
            d = "84" + d.substring(1);
        }
        return MOBILE.matcher(d).matches() ? Optional.of(d) : Optional.empty();
    }

    /** {@code 84912345678} → {@code 0912***678}: for logs and messages, never the full number. */
    public static String mask(String normalized) {
        if (normalized == null || normalized.length() < 11) {
            return "***";
        }
        return "0" + normalized.substring(2, 5) + "***" + normalized.substring(normalized.length() - 3);
    }
}
