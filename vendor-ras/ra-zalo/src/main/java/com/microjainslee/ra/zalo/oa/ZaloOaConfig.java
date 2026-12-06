/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo.oa;

import java.time.Duration;

/**
 * Zalo Official Account credentials (app at developers.zalo.me linked to a verified OA).
 *
 * @param appId          {@code app_id}
 * @param appSecret      app secret, sent only as the {@code secret_key} header of OAuth calls
 * @param oauthBaseUrl   default {@code https://oauth.zaloapp.com}
 * @param openApiBaseUrl default {@code https://openapi.zalo.me} (OA messages)
 * @param businessBaseUrl default {@code https://business.openapi.zalo.me} (ZNS)
 * @param znsDevelopment send ZNS with {@code mode=development} (delivered only to the OA's
 *                       admins/testers, not billed) — keep true until templates are approved
 * @param timeout        per-call budget
 */
public record ZaloOaConfig(String appId, String appSecret, String oauthBaseUrl, String openApiBaseUrl,
                           String businessBaseUrl, boolean znsDevelopment, Duration timeout) {

    public ZaloOaConfig {
        appId = appId == null ? "" : appId.trim();
        appSecret = appSecret == null ? "" : appSecret.trim();
        oauthBaseUrl = base(oauthBaseUrl, "https://oauth.zaloapp.com");
        openApiBaseUrl = base(openApiBaseUrl, "https://openapi.zalo.me");
        businessBaseUrl = base(businessBaseUrl, "https://business.openapi.zalo.me");
        timeout = timeout == null || timeout.isNegative() || timeout.isZero() ? Duration.ofSeconds(15) : timeout;
    }

    public static ZaloOaConfig of(String appId, String appSecret) {
        return new ZaloOaConfig(appId, appSecret, null, null, null, true, null);
    }

    private static String base(String v, String dflt) {
        return v == null || v.isBlank() ? dflt : v.trim().replaceAll("/+$", "");
    }

    public boolean configured() {
        return !appId.isEmpty() && !appSecret.isEmpty();
    }

    @Override
    public String toString() {
        return "ZaloOaConfig[appId=" + appId + ", appSecret=" + (appSecret.isEmpty() ? "<none>" : "<set>")
                + ", znsDevelopment=" + znsDevelopment + "]";
    }
}
