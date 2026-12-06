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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Transport seam of {@link ZaloBotApi}: one Bot API method call, JSON in, raw reply out. The
 * default is the JDK {@link HttpClient}; tests pass a lambda.
 *
 * <p>The reply carries the HTTP status and the body as-is — Zalo puts {@code error_code} and
 * {@code description} in the body of non-2xx replies, so the body is never swallowed.</p>
 */
@FunctionalInterface
public interface ZaloTransport {

    /** Raw HTTP reply. */
    record Reply(int status, String body) {
    }

    /**
     * POSTs {@code json} to {@code <baseUrl>/bot<token>/<method>}.
     *
     * @throws IOException          transport failure (connect, TLS, timeout)
     * @throws InterruptedException interrupted while waiting
     */
    Reply post(ZaloConfig config, String method, String json, Duration timeout)
            throws IOException, InterruptedException;

    /**
     * JDK HttpClient transport, HTTP/1.1 (no h2c upgrade surprises), UTF-8 JSON. The token is
     * part of the URL, so exceptions are rethrown without it.
     */
    static ZaloTransport jdk(Duration connectTimeout) {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return (cfg, method, json, timeout) -> {
            HttpRequest req = HttpRequest.newBuilder(URI.create(cfg.methodUrl(method)))
                    .timeout(timeout)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            try {
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new Reply(resp.statusCode(), resp.body() == null ? "" : resp.body());
            } catch (IOException e) {
                // HttpClient messages may echo the URI, which embeds the token.
                IOException clean = new IOException(method + ": " + e.getClass().getSimpleName()
                        + (e instanceof java.net.http.HttpTimeoutException ? " (timeout)" : ""));
                if (e instanceof java.net.http.HttpTimeoutException) {
                    throw new java.net.http.HttpTimeoutException(clean.getMessage());
                }
                throw clean;
            }
        };
    }
}
