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

import java.time.Duration;

/**
 * Endpoint configuration of {@link ZaloRaEndpoint}.
 *
 * @param raName        RA entity name, the {@code @InjectRa(name=…)} key (default {@code zalo-ra})
 * @param baseUrl       Bot API root (default {@code https://bot-api.zaloplatforms.com})
 * @param token         bot token from "Zalo Bot Creator" ({@code 12345689:abc-xyz}); never logged
 * @param inbound       how updates arrive: {@code NONE} (send only), {@code POLLING} (getUpdates,
 *                      development) or {@code WEBHOOK} (the host's HTTP layer feeds
 *                      {@link ZaloRaEndpoint#onWebhook})
 * @param webhookSecret {@code secret_token} given to setWebhook (8–256 chars); Zalo echoes it in
 *                      {@code X-Bot-Api-Secret-Token} and every webhook call is checked against it
 * @param timeout       per-call budget of outbound methods
 * @param pollSeconds   getUpdates long-poll timeout
 * @param maxConcurrent in-flight cap of outbound calls; excess is shed, not queued
 */
public record ZaloConfig(String raName, String baseUrl, String token, Inbound inbound, String webhookSecret,
                         Duration timeout, int pollSeconds, int maxConcurrent) {

    public static final String DEFAULT_RA_NAME = "zalo-ra";
    public static final String DEFAULT_BASE_URL = "https://bot-api.zaloplatforms.com";

    /** Inbound update delivery. getUpdates and a webhook are mutually exclusive on Zalo's side. */
    public enum Inbound {
        NONE,
        POLLING,
        WEBHOOK
    }

    public ZaloConfig {
        raName = raName == null || raName.isBlank() ? DEFAULT_RA_NAME : raName.trim();
        baseUrl = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.trim().replaceAll("/+$", "");
        token = token == null ? "" : token.trim();
        inbound = inbound == null ? Inbound.NONE : inbound;
        webhookSecret = webhookSecret == null ? "" : webhookSecret.trim();
        timeout = timeout == null || timeout.isNegative() || timeout.isZero() ? Duration.ofSeconds(15) : timeout;
        pollSeconds = pollSeconds <= 0 ? 30 : pollSeconds;
        maxConcurrent = maxConcurrent <= 0 ? 8 : maxConcurrent;
    }

    /** Send-only configuration with defaults. */
    public static ZaloConfig of(String token) {
        return new ZaloConfig(DEFAULT_RA_NAME, DEFAULT_BASE_URL, token, Inbound.NONE, "", null, 30, 8);
    }

    /** Configured = there is a token. Says nothing about whether Zalo accepts it. */
    public boolean configured() {
        return !token.isEmpty();
    }

    /** {@code <base>/bot<token>/<method>} — contains the token: never log it. */
    String methodUrl(String method) {
        return baseUrl + "/bot" + token + "/" + method;
    }

    @Override
    public String toString() {
        // Never print the token or the webhook secret.
        return "ZaloConfig[raName=" + raName + ", baseUrl=" + baseUrl + ", token="
                + (token.isEmpty() ? "<none>" : "<set>") + ", inbound=" + inbound + ", webhookSecret="
                + (webhookSecret.isEmpty() ? "<none>" : "<set>") + ", timeout=" + timeout + ", maxConcurrent="
                + maxConcurrent + "]";
    }
}
