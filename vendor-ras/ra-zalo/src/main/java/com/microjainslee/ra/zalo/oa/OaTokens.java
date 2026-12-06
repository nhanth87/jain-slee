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

/**
 * One OA token pair. Zalo returns a NEW refresh token with every refresh and the old one stops
 * working, so the pair must be persisted after each refresh ({@link OaTokenStore#save}).
 *
 * @param accessToken    sent as the {@code access_token} header
 * @param refreshToken   for {@code grant_type=refresh_token}
 * @param expiresAtEpochMs access token expiry (0 = unknown)
 */
public record OaTokens(String accessToken, String refreshToken, long expiresAtEpochMs) {

    public OaTokens {
        accessToken = accessToken == null ? "" : accessToken;
        refreshToken = refreshToken == null ? "" : refreshToken;
    }

    /** Expired, or expiring within {@code skewMs}. Unknown expiry counts as valid. */
    public boolean expiresWithin(long skewMs, long nowMs) {
        return accessToken.isEmpty() || expiresAtEpochMs > 0 && nowMs + skewMs >= expiresAtEpochMs;
    }

    @Override
    public String toString() {
        return "OaTokens[accessToken=" + (accessToken.isEmpty() ? "<none>" : "<set>") + ", refreshToken="
                + (refreshToken.isEmpty() ? "<none>" : "<set>") + ", expiresAt=" + expiresAtEpochMs + "]";
    }
}
