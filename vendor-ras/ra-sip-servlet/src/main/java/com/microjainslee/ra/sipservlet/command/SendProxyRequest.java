/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.command;

/**
 * Forward an inbound SIP request as a proxy (RFC 3261 §16) instead of
 * re-originating it as a B2BUA relay leg.
 *
 * <p>The RA validates the raw request (§16.3), then forwards it (§16.4–§16.6)
 * with its own Via (fresh branch) and a decremented Max-Forwards, keeping the
 * originator's Call-ID, From/To tags, Contact and every end-to-end header and
 * body byte-preserved. No {@code DialogRegistry} state is created and no tag is
 * rewritten for the forwarded request.</p>
 *
 * <p>{@code rawRequest} is the full request text (start line + headers + body)
 * the proxy core wants forwarded. {@code targetUri} is the next-hop target the
 * proxy core computed (§16.5); by default it also becomes the forwarded
 * request's Request-URI (§16.6 item 2). When the proxy core's target set is the
 * received Request-URI itself — a loose-routing hop with a Route value still
 * remaining (RFC 3261 §16.12.1.1, rfc3261.txt:6671-6677: the proxy forwards to
 * the topmost Route and does not change the Request-URI) — it passes that URI
 * as {@code requestUri}; {@code targetUri} then selects only the next hop
 * (§16.6 item 7). Blank {@code requestUri} keeps the default. {@code recordRoute}
 * selects §16.6 item 4 Record-Route insertion (stay on the dialog path); it
 * defaults to {@code false} so the minimal forward modifies only Via and
 * Max-Forwards. A caller that already inserted its own Record-Route value into
 * {@code rawRequest} MUST pass {@code false}: §16.6 item 4 allows exactly one
 * value per proxy.</p>
 */
public record SendProxyRequest(
        String callId,
        String rawRequest,
        String targetUri,
        boolean recordRoute,
        String requestUri
) implements SipOutboundCommand {

    public SendProxyRequest {
        rawRequest = rawRequest == null ? "" : rawRequest;
        targetUri = targetUri == null ? "" : targetUri.trim();
        requestUri = requestUri == null ? "" : requestUri.trim();
    }

    public SendProxyRequest(String callId, String rawRequest, String targetUri, boolean recordRoute) {
        this(callId, rawRequest, targetUri, recordRoute, null);
    }

    /** Minimal forward: no Record-Route (§16.6 item 4 is the proxy's choice). */
    public SendProxyRequest(String callId, String rawRequest, String targetUri) {
        this(callId, rawRequest, targetUri, false);
    }
}
