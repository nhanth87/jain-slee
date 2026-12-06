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

import java.util.ArrayList;
import java.util.List;

/**
 * Splits text into sendMessage-sized pieces (Zalo: 1–2000 characters). Cuts at the last
 * paragraph break, then line break, then space inside the limit; a run with none of those is
 * cut hard. Never splits a UTF-16 surrogate pair.
 */
public final class TextChunker {

    public static final int MAX_TEXT = 2000;

    private TextChunker() {
    }

    public static List<String> split(String text) {
        return split(text, MAX_TEXT);
    }

    public static List<String> split(String text, int max) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        String rest = text.strip();
        while (rest.length() > max) {
            int cut = lastBreak(rest, max);
            out.add(rest.substring(0, cut).strip());
            rest = rest.substring(cut).strip();
        }
        if (!rest.isEmpty()) {
            out.add(rest);
        }
        out.removeIf(String::isEmpty);
        return out;
    }

    private static int lastBreak(String s, int max) {
        for (String sep : new String[] {"\n\n", "\n", " "}) {
            int i = s.lastIndexOf(sep, max - sep.length());
            if (i > max / 2) {
                return i + sep.length();
            }
        }
        int cut = max;
        if (Character.isHighSurrogate(s.charAt(cut - 1))) {
            cut--;
        }
        return cut;
    }
}
