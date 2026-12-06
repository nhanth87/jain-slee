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
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Transport seam of the OA / ZNS / OAuth clients ({@code openapi.zalo.me},
 * {@code business.openapi.zalo.me}, {@code oauth.zaloapp.com}), which authenticate with headers
 * ({@code access_token}, {@code secret_key}) instead of a token in the path. Tests pass a lambda.
 */
@FunctionalInterface
public interface ZaloHttp {

    /**
     * One call. {@code body == null} = GET.
     *
     * @throws IOException          transport failure; the message never carries header values
     * @throws InterruptedException interrupted while waiting
     */
    ZaloTransport.Reply send(String url, Map<String, String> headers, String contentType, String body,
                             Duration timeout) throws IOException, InterruptedException;

    /** JDK HttpClient, HTTP/1.1, UTF-8. */
    static ZaloHttp jdk(Duration connectTimeout) {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return (url, headers, contentType, body, timeout) -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                    .header("Accept", "application/json");
            headers.forEach(b::header);
            if (body == null) {
                b.GET();
            } else {
                b.header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofString(body,
                        StandardCharsets.UTF_8));
            }
            try {
                HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new ZaloTransport.Reply(r.statusCode(), r.body() == null ? "" : r.body());
            } catch (HttpTimeoutException e) {
                throw new HttpTimeoutException("timeout");
            } catch (IOException e) {
                throw new IOException(e.getClass().getSimpleName());
            }
        };
    }
}
