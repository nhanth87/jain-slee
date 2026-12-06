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

import com.fasterxml.jackson.databind.JsonNode;
import com.microjainslee.ra.zalo.ZaloApiException;
import com.microjainslee.ra.zalo.ZaloEnvelope;
import com.microjainslee.ra.zalo.ZaloHttp;
import com.microjainslee.ra.zalo.ZaloTransport;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * OA access-token lifecycle (OAuth v4) shared by {@link ZaloOaApi} and the ZNS client.
 *
 * <ul>
 *   <li>Refreshes ahead of expiry, and once more when Zalo answers "invalid access token".</li>
 *   <li>Saves the rotated pair to the {@link OaTokenStore} before using it — the old refresh
 *       token is dead from that moment.</li>
 *   <li>One refresh at a time ({@code synchronized}); concurrent callers reuse its result.</li>
 * </ul>
 */
public final class OaSession {

    private static final Logger LOG = LogManager.getLogger(OaSession.class);
    /** Refresh this long before the access token expires. */
    private static final long SKEW_MS = 5 * 60_000L;
    /** Codes the OA/ZNS APIs use for an invalid or expired access token. */
    static final Set<Integer> INVALID_TOKEN = Set.of(-216, -124);

    private final ZaloOaConfig config;
    private final ZaloHttp http;
    private final OaTokenStore store;
    private final LongSupplier clock;

    public OaSession(ZaloOaConfig config, ZaloHttp http, OaTokenStore store, LongSupplier clock) {
        this.config = config;
        this.http = http;
        this.store = store;
        this.clock = clock;
    }

    public OaSession(ZaloOaConfig config, ZaloHttp http, OaTokenStore store) {
        this(config, http, store, System::currentTimeMillis);
    }

    /** A usable access token, refreshing first when it is missing or about to expire. */
    public synchronized String accessToken() throws ZaloApiException {
        OaTokens t = store.load();
        if (t.expiresWithin(SKEW_MS, clock.getAsLong())) {
            t = refresh(t.accessToken());
        }
        return t.accessToken();
    }

    /**
     * Refreshes unless another caller already replaced {@code staleAccessToken}.
     *
     * @return the current pair after the refresh
     */
    public synchronized OaTokens refresh(String staleAccessToken) throws ZaloApiException {
        OaTokens current = store.load();
        if (!current.accessToken().isEmpty() && !current.accessToken().equals(staleAccessToken)
                && !current.expiresWithin(SKEW_MS, clock.getAsLong())) {
            return current; // someone refreshed while we waited
        }
        if (current.refreshToken().isEmpty()) {
            throw new ZaloApiException("oauth/refresh", -216, "no refresh token — authorise the OA again");
        }
        JsonNode r = form("oauth/refresh", Map.of("refresh_token", current.refreshToken(), "app_id", config.appId(),
                "grant_type", "refresh_token"));
        OaTokens next = tokens(r, current.refreshToken());
        store.save(next);
        LOG.info("[zalo-oa] access token refreshed (expires in {} s)", r.path("expires_in").asLong(0));
        return next;
    }

    /** First authorisation: exchanges the code from {@code /v4/oa/permission} (PKCE verifier optional). */
    public synchronized OaTokens exchangeCode(String code, String codeVerifier) throws ZaloApiException {
        Map<String, String> f = new java.util.LinkedHashMap<>();
        f.put("code", code);
        f.put("app_id", config.appId());
        f.put("grant_type", "authorization_code");
        if (codeVerifier != null && !codeVerifier.isBlank()) {
            f.put("code_verifier", codeVerifier);
        }
        OaTokens t = tokens(form("oauth/code", f), "");
        store.save(t);
        return t;
    }

    /** Browser URL that starts OA authorisation. */
    public String permissionUrl(String redirectUri, String state, String codeChallenge) {
        StringBuilder u = new StringBuilder(config.oauthBaseUrl()).append("/v4/oa/permission?app_id=")
                .append(enc(config.appId())).append("&redirect_uri=").append(enc(redirectUri))
                .append("&state=").append(enc(state));
        if (codeChallenge != null && !codeChallenge.isBlank()) {
            u.append("&code_challenge=").append(enc(codeChallenge)).append("&code_challenge_method=S256");
        }
        return u.toString();
    }

    private OaTokens tokens(JsonNode r, String previousRefresh) throws ZaloApiException {
        JsonNode d = r.has("access_token") ? r : r.path("data");
        String access = d.path("access_token").asText("");
        if (access.isEmpty()) {
            throw new ZaloApiException("oauth", r.path("error").asInt(-1),
                    r.path("error_description").asText(r.path("message").asText("no access_token in reply")));
        }
        long expiresIn = d.path("expires_in").asLong(0);
        String refresh = d.path("refresh_token").asText(previousRefresh);
        return new OaTokens(access, refresh, expiresIn > 0 ? clock.getAsLong() + expiresIn * 1000 : 0);
    }

    private JsonNode form(String method, Map<String, String> fields) throws ZaloApiException {
        if (!config.configured()) {
            throw new ZaloApiException(method, 401, "OA app_id / app secret not configured");
        }
        StringBuilder body = new StringBuilder();
        fields.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&").append(enc(k)).append('=').append(enc(v)));
        ZaloTransport.Reply reply;
        try {
            reply = http.send(config.oauthBaseUrl() + "/v4/oa/access_token", Map.of("secret_key", config.appSecret()),
                    "application/x-www-form-urlencoded", body.toString(), config.timeout());
        } catch (HttpTimeoutException e) {
            throw new ZaloApiException(method, -1, "timeout");
        } catch (IOException e) {
            throw new ZaloApiException(method, -1, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ZaloApiException(method, -1, "interrupted");
        }
        // OAuth success replies carry no "error" field; ZaloEnvelope treats that as 0.
        return ZaloEnvelope.root(method, reply);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    public ZaloOaConfig config() {
        return config;
    }

    public ZaloHttp http() {
        return http;
    }

    /**
     * Runs {@code call} with the current access token; on an invalid-token answer refreshes once
     * and runs it again.
     */
    public JsonNode withToken(String method, TokenCall call) throws ZaloApiException {
        String token = accessToken();
        try {
            return call.run(token);
        } catch (ZaloApiException e) {
            if (!INVALID_TOKEN.contains(e.errorCode())) {
                throw e;
            }
            LOG.info("[zalo-oa] {}: access token rejected ({}), refreshing once", method, e.errorCode());
            return call.run(refresh(token).accessToken());
        }
    }

    /** A call made with an access token. */
    @FunctionalInterface
    public interface TokenCall {
        JsonNode run(String accessToken) throws ZaloApiException;
    }

    /** GET/POST JSON with the {@code access_token} header; returns the envelope root. */
    public JsonNode call(String method, String url, String jsonBody) throws ZaloApiException {
        return withToken(method, token -> {
            ZaloTransport.Reply reply;
            try {
                reply = http.send(url, Map.of("access_token", token), "application/json", jsonBody, config.timeout());
            } catch (HttpTimeoutException e) {
                throw new ZaloApiException(method, -1, "timeout");
            } catch (IOException e) {
                throw new ZaloApiException(method, -1, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ZaloApiException(method, -1, "interrupted");
            }
            return ZaloEnvelope.root(method, reply);
        });
    }
}
