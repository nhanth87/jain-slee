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

import java.time.Duration;
import java.util.Objects;

/**
 * Endpoint configuration of {@link LlmRaEndpoint}.
 *
 * @param raName          RA entity name, the {@code @InjectRa(name=…)} key (default {@code llm-ra})
 * @param baseUrl         API root up to and excluding {@code /chat/completions}
 *                        (e.g. {@code https://api.openai.com/v1}, {@code http://127.0.0.1:11434/v1})
 * @param apiKey          bearer token; blank for local endpoints that need none (Ollama, vLLM)
 * @param model           model id sent with every request
 * @param timeout         per-call budget (connect + full response)
 * @param temperature     default sampling temperature
 * @param maxTokens       default completion cap, &lt;= 0 = endpoint default
 * @param maxConcurrent   in-flight cap; excess calls are shed as UNAVAILABLE, not queued
 * @param circuitOpenAfter consecutive failures that open the circuit
 * @param circuitRetry    how long an open circuit sheds before one trial call
 */
public record LlmConfig(String raName, String baseUrl, String apiKey, String model, Duration timeout,
                        double temperature, int maxTokens, int maxConcurrent, int circuitOpenAfter,
                        Duration circuitRetry) {

    public static final String DEFAULT_RA_NAME = "llm-ra";

    public LlmConfig {
        raName = raName == null || raName.isBlank() ? DEFAULT_RA_NAME : raName.trim();
        baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        apiKey = apiKey == null ? "" : apiKey.trim();
        model = model == null ? "" : model.trim();
        timeout = timeout == null || timeout.isNegative() || timeout.isZero() ? Duration.ofSeconds(60) : timeout;
        maxConcurrent = maxConcurrent <= 0 ? 16 : maxConcurrent;
        circuitOpenAfter = circuitOpenAfter <= 0 ? 3 : circuitOpenAfter;
        circuitRetry = circuitRetry == null || circuitRetry.isNegative() ? Duration.ofSeconds(30) : circuitRetry;
    }

    /** Builder-free factory with the usual defaults. */
    public static LlmConfig of(String baseUrl, String apiKey, String model) {
        return new LlmConfig(DEFAULT_RA_NAME, baseUrl, apiKey, model, Duration.ofSeconds(60), 0.2, 0, 16, 3,
                Duration.ofSeconds(30));
    }

    /** Configured = there is somewhere to send requests and a model to ask for. */
    public boolean configured() {
        return !baseUrl.isEmpty() && !model.isEmpty();
    }

    public String completionsUrl() {
        return baseUrl + "/chat/completions";
    }

    @Override
    public String toString() {
        // Never print the key.
        return "LlmConfig[raName=" + raName + ", baseUrl=" + baseUrl + ", model=" + model + ", apiKey="
                + (apiKey.isEmpty() ? "<none>" : "<set>") + ", timeout=" + timeout + ", maxConcurrent="
                + maxConcurrent + "]";
    }

    public LlmConfig withRaName(String name) {
        return new LlmConfig(Objects.requireNonNull(name), baseUrl, apiKey, model, timeout, temperature, maxTokens,
                maxConcurrent, circuitOpenAfter, circuitRetry);
    }
}
