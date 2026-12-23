/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.command;

import java.util.List;
import java.util.Map;

/**
 * Out-of-dialog REGISTER toward next CSCF hop (Mw) — P→I or I→S.
 *
 * <p>{@code requestUri} is the registrar / next CSCF SIP URI; for a third-party REGISTER to an AS
 * (TS 24.229 §5.4.1.7) it is the AS URI, {@code contactUri} the S-CSCF's own SIP URI and
 * {@code expires} the registration expiration interval (zero on deregistration, item f).
 * {@code extensionHeaders} whitelist IMS headers (Path, Authorization, …).
 *
 * <p>{@code integrityProtected} rewrites that parameter of the Authorization header field
 * (RFC 3329 §2.2): {@code null} leaves the relayed value untouched, the empty string removes it
 * (TS 24.229 §5.2.2.1 step 4B, the UE's value) and a non-empty value sets it
 * ({@code yes} / {@code no} for IMS AKA, §5.2.2.2 step 1; {@code ip-assoc-yes} /
 * {@code ip-assoc-pending} for SIP digest, §5.2.2.3 step 1).
 */
public record SendRegister(
        String callId,
        String requestUri,
        String fromUri,
        String toUri,
        String contactUri,
        int expires,
        Map<String, List<String>> extensionHeaders,
        String integrityProtected
) implements SipOutboundCommand {

    public SendRegister {
        contactUri = contactUri == null ? "" : contactUri;
        expires = Math.max(0, expires);
        extensionHeaders = copyExt(extensionHeaders);
        integrityProtected = integrityProtected == null ? null : integrityProtected.trim();
    }

    public SendRegister(String callId, String requestUri, String fromUri, String toUri,
                        String contactUri, int expires, Map<String, List<String>> extensionHeaders) {
        this(callId, requestUri, fromUri, toUri, contactUri, expires, extensionHeaders, null);
    }

    public SendRegister(String callId, String requestUri, String fromUri, String toUri,
                        String contactUri, int expires) {
        this(callId, requestUri, fromUri, toUri, contactUri, expires, Map.of(), null);
    }

    private static Map<String, List<String>> copyExt(Map<String, List<String>> src) {
        if (src == null || src.isEmpty()) {
            return Map.of();
        }
        java.util.LinkedHashMap<String, List<String>> out = new java.util.LinkedHashMap<>();
        for (var e : src.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) {
                continue;
            }
            out.put(e.getKey(), List.copyOf(e.getValue()));
        }
        return out.isEmpty() ? Map.of() : Map.copyOf(out);
    }
}
