/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.llm;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Transport seam of {@link LlmRaEndpoint}: request JSON in, response JSON out. The default
 * is the JDK {@link HttpClient}; tests and in-process fakes pass a lambda.
 */
@FunctionalInterface
public interface LlmTransport {

    /**
     * Sends one completion request.
     *
     * @throws IOException          transport failure or non-2xx status (message carries the status)
     * @throws InterruptedException interrupted while waiting
     */
    String post(LlmConfig config, String requestJson) throws IOException, InterruptedException;

    /** JDK HttpClient transport (HTTP/1.1 + HTTP/2, TLS from the JVM trust store). */
    static LlmTransport jdk(Duration connectTimeout) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return (cfg, body) -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(cfg.completionsUrl()))
                    .timeout(cfg.timeout())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (!cfg.apiKey().isEmpty()) {
                b.header("Authorization", "Bearer " + cfg.apiKey());
            }
            HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                String s = resp.body() == null ? "" : resp.body();
                throw new IOException("HTTP " + resp.statusCode() + ": " + (s.length() > 300 ? s.substring(0, 300) : s));
            }
            return resp.body();
        };
    }
}
