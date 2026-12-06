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

/**
 * Outcome of one chat completion. Never thrown — every failure is a value, so an SBB
 * can branch on {@link #status()} without try/catch and a dead endpoint can never
 * leave a caller waiting.
 *
 * @param reqId            correlation id from the command
 * @param status           outcome class
 * @param content          assistant text ({@link Status#OK} only, else empty)
 * @param model            model name reported by the endpoint
 * @param finishReason     {@code stop}, {@code length}, … as reported
 * @param promptTokens     usage, -1 when not reported
 * @param completionTokens usage, -1 when not reported
 * @param latencyMs        wall time of the call
 * @param error            short diagnostic for non-OK outcomes (never the API key)
 */
public record ChatCompletionResult(String reqId, Status status, String content, String model,
                                   String finishReason, int promptTokens, int completionTokens,
                                   long latencyMs, String error) {

    /** Outcome classes. Only {@link #OK} carries content. */
    public enum Status {
        /** Completion received. */
        OK,
        /** Endpoint answered non-2xx or an unparseable body. */
        ERROR,
        /** No answer within the configured timeout. */
        TIMEOUT,
        /** Shed locally: circuit open, concurrency cap reached, or RA inactive. */
        UNAVAILABLE,
        /** No base URL / model configured — the RA never calls out. */
        NOT_CONFIGURED
    }

    public ChatCompletionResult {
        content = content == null ? "" : content;
        model = model == null ? "" : model;
        finishReason = finishReason == null ? "" : finishReason;
        error = error == null ? "" : error;
    }

    public boolean ok() {
        return status == Status.OK;
    }

    /** True when the endpoint cut the answer at its token limit. */
    public boolean truncated() {
        return "length".equals(finishReason);
    }

    static ChatCompletionResult failure(String reqId, Status status, String error, long latencyMs) {
        return new ChatCompletionResult(reqId, status, "", "", "", -1, -1, latencyMs, error);
    }
}
