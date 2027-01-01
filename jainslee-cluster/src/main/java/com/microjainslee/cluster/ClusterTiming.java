/*
 * micro-jainslee 1.1.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */


package com.microjainslee.cluster;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Failure-detection budget of the cluster, applied to every JGroups stack and every
 * clustered cache {@link ClusterManager} creates. A member that is frozen or cut off is
 * out of the view after about {@code fdTimeout + fdInterval + verify}; a process that
 * died is noticed by {@code FD_SOCK2} after {@code verify}.
 *
 * <p>Each value is a system property {@code microjainslee.cluster.<name>}:
 * {@code fd-timeout-ms}, {@code fd-interval-ms}, {@code fd-verify-ms},
 * {@code merge-min-ms}, {@code merge-max-ms}, {@code remote-timeout-ms}. All members
 * must use the same values.
 *
 * @param remoteTimeoutMs bound of one replicated write. Longer than the detection, so a
 *                        write that meets a frozen member completes once that member is
 *                        excluded instead of failing
 */
public record ClusterTiming(long fdTimeoutMs, long fdIntervalMs, long verifyMs,
                            long mergeMinMs, long mergeMaxMs, long remoteTimeoutMs) {

    public static final String PREFIX = "microjainslee.cluster.";
    public static final ClusterTiming DEFAULT = new ClusterTiming(3_000, 500, 1_000, 1_000, 3_000, 7_500);

    private static final int MIN_HEARTBEATS = 4;

    public ClusterTiming {
        require(fdIntervalMs >= 100, "fd-interval-ms must be >= 100");
        require(fdTimeoutMs >= MIN_HEARTBEATS * fdIntervalMs,
                "fd-timeout-ms must cover at least " + MIN_HEARTBEATS + " heartbeats");
        require(verifyMs >= 100, "fd-verify-ms must be >= 100");
        require(mergeMinMs >= 500 && mergeMaxMs > mergeMinMs, "merge-min-ms must be >= 500 and < merge-max-ms");
        require(remoteTimeoutMs > fdTimeoutMs + fdIntervalMs + verifyMs,
                "remote-timeout-ms must exceed fd-timeout-ms + fd-interval-ms + fd-verify-ms");
    }

    public static ClusterTiming fromSystemProperties() {
        return new ClusterTiming(
                value("fd-timeout-ms", DEFAULT.fdTimeoutMs),
                value("fd-interval-ms", DEFAULT.fdIntervalMs),
                value("fd-verify-ms", DEFAULT.verifyMs),
                value("merge-min-ms", DEFAULT.mergeMinMs),
                value("merge-max-ms", DEFAULT.mergeMaxMs),
                value("remote-timeout-ms", DEFAULT.remoteTimeoutMs));
    }

    /** Longest time a frozen or cut-off member stays in the view, without scheduling delay. */
    public long detectionBudgetMs() {
        return fdTimeoutMs + fdIntervalMs + verifyMs;
    }

    /**
     * Spread between the moments both sides of a cut notice it: each side last heard the
     * other up to one interval before the cut and checks once per interval.
     */
    public long detectionSkewMs() {
        return 2 * fdIntervalMs;
    }

    /** Replace the failure-detection protocols of a JGroups stack; fails if one is missing. */
    String applyTo(String stackXml) {
        String xml = replace(stackXml, "FD_ALL3", "<FD_ALL3 timeout=\"" + fdTimeoutMs + "\" interval=\""
                + fdIntervalMs + "\"/>");
        xml = replace(xml, "VERIFY_SUSPECT2", "<VERIFY_SUSPECT2 timeout=\"" + verifyMs + "\"/>");
        return replace(xml, "MERGE3", "<MERGE3 min_interval=\"" + mergeMinMs + "\" max_interval=\""
                + mergeMaxMs + "\"/>");
    }

    private static String replace(String xml, String protocol, String element) {
        Matcher m = Pattern.compile("<" + protocol + "\\b[^>]*/>").matcher(xml);
        require(m.find(), "JGroups stack has no " + protocol);
        String out = xml.substring(0, m.start()) + element + xml.substring(m.end());
        require(!m.find(), "JGroups stack has more than one " + protocol);
        return out;
    }

    private static long value(String name, long fallback) {
        String raw = System.getProperty(PREFIX + name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(PREFIX + name + " is not a number: " + raw, e);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }
}
