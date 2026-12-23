/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.sipservlet.ims;

import java.util.List;

/**
 * 3GPP / IMS SIP private headers (TS 24.229) plus VoLTE/VoNR negotiation
 * headers that must survive SIP edge hops (signaling-only, not SBC) for 4G→5G→6G.
 *
 * <p>Whitelist only — never forward arbitrary headers (open redirect / spoof).</p>
 */
public final class ImsSipHeaderNames {

    /** Identity / charging / access (TS 24.229). */
    public static final String P_ASSERTED_IDENTITY = "P-Asserted-Identity";
    public static final String P_PREFERRED_IDENTITY = "P-Preferred-Identity";
    public static final String P_ACCESS_NETWORK_INFO = "P-Access-Network-Info";
    public static final String P_CHARGING_VECTOR = "P-Charging-Vector";
    public static final String P_CHARGING_FUNCTION_ADDRESSES = "P-Charging-Function-Addresses";
    public static final String P_VISITED_NETWORK_ID = "P-Visited-Network-ID";
    public static final String P_CALLED_PARTY_ID = "P-Called-Party-ID";
    public static final String P_ASSOCIATED_URI = "P-Associated-URI";
    public static final String P_EARLY_MEDIA = "P-Early-Media";

    /** Feature / cellular (5G VoNR and beyond). */
    public static final String FEATURE_CAPS = "Feature-Caps";
    public static final String CELLULAR_NETWORK_INFO = "Cellular-Network-Info";

    /** IMS security agreement (RFC 3329) — AKA / IPsec toward UE. */
    public static final String SECURITY_CLIENT = "Security-Client";
    public static final String SECURITY_SERVER = "Security-Server";
    public static final String SECURITY_VERIFY = "Security-Verify";

    /**
     * RFC 3329 §2.2 / TS 24.229 §5.2.2.1 step 4B: the {@code integrity-protected} parameter of the
     * Authorization header field (values {@code yes}, {@code no}, {@code ip-assoc-yes},
     * {@code ip-assoc-pending}). It is a header-field parameter, not a header.
     */
    public static final String INTEGRITY_PROTECTED = "integrity-protected";

    /** RFC 3327 Path header (REGISTER carries the P-CSCF's flow token, TS 24.229 §5.2.2.1). */
    public static final String PATH = "Path";

    /** Option tags critical for VoLTE (100rel, precondition, sec-agree). */
    public static final String REQUIRE = "Require";
    public static final String SUPPORTED = "Supported";
    public static final String PROXY_REQUIRE = "Proxy-Require";

    /** RFC 3262 100rel sequencing: RSeq on 1xx, RAck on PRACK. */
    public static final String RSEQ = "RSeq";
    public static final String RACK = "RAck";

    /** RFC 4028 session timers — End-to-End / proxy dialog keep-alive. */
    public static final String SESSION_EXPIRES = "Session-Expires";
    public static final String MIN_SE = "Min-SE";

    /** Elisa lab correlates (ISC → FreeSWITCH dialplan / CDR). */
    public static final String X_ELISA_SIP_CALL_ID = "X-Elisa-Sip-Call-Id";
    public static final String X_ELISA_ICID = "X-Elisa-Icid";
    public static final String X_ELISA_IMPI = "X-Elisa-Impi";
    public static final String X_ELISA_IMPU = "X-Elisa-Impu";
    public static final String X_ELISA_CSCF_ROLE = "X-Elisa-Cscf-Role";

    /** RFC 3323 privacy (OIR / MMTel-lite). */
    public static final String PRIVACY = "Privacy";

    /**
     * Ordered whitelist extracted from inbound INVITE and eligible for
     * outbound {@code SendInvite} extension headers.
     */
    public static final List<String> INVITE_PRESERVE = List.of(
            P_ASSERTED_IDENTITY,
            P_PREFERRED_IDENTITY,
            P_ACCESS_NETWORK_INFO,
            P_CHARGING_VECTOR,
            P_CHARGING_FUNCTION_ADDRESSES,
            P_VISITED_NETWORK_ID,
            P_CALLED_PARTY_ID,
            P_ASSOCIATED_URI,
            P_EARLY_MEDIA,
            FEATURE_CAPS,
            CELLULAR_NETWORK_INFO,
            SECURITY_CLIENT,
            SECURITY_SERVER,
            SECURITY_VERIFY,
            REQUIRE,
            SUPPORTED,
            SESSION_EXPIRES,
            MIN_SE,
            PRIVACY,
            // TS 24.229 §5.1.3.1 / §5.4.3.2: IMS communication service and caller preferences.
            "P-Preferred-Service",
            "P-Asserted-Service",
            "Accept-Contact",
            "Allow",
            "Reason",
            X_ELISA_SIP_CALL_ID,
            X_ELISA_ICID,
            X_ELISA_IMPI,
            X_ELISA_IMPU,
            X_ELISA_CSCF_ROLE,
            // Route set by the SBBs (core-constructed, not copied from the UE):
            // AS + ODi routes on ISC (TS 24.229 §5.4.3.2 step 5a, §5.4.3.4) and the
            // registered Path on terminating INVITEs (§5.4.3.3 step 10d). Without it
            // those requests reach the next hop with no Route on the wire (RFC 3261 §20.34).
            "Route"
            // Proxy-Require intentionally omitted — proxy must 420 if unsatisfied (RFC 3261 §16.3)
    );

    /**
     * Whitelist for outbound {@code SendRegister} (Mw hop Path / AKA / sec-agree).
     */
    public static final List<String> REGISTER_PRESERVE = List.of(
            "Path",
            "Authorization",
            "Proxy-Authorization",
            P_ACCESS_NETWORK_INFO,
            P_VISITED_NETWORK_ID,
            P_CHARGING_VECTOR,
            SECURITY_CLIENT,
            SECURITY_VERIFY,
            REQUIRE,
            SUPPORTED
    );

    /**
     * Headers P/I must copy when relaying 401/200 REGISTER (Digest/AKA + Path).
     * Contact is hop-local — not relayed.
     */
    public static final List<String> RESPONSE_RELAY = List.of(
            "WWW-Authenticate",
            "Authentication-Info",
            "Service-Route",
            "Path",
            P_ASSOCIATED_URI,
            // TS 24.229 §4.1 NOTE 5: the CSCFs are transparent to what the far end answers.
            P_ASSERTED_IDENTITY,
            P_EARLY_MEDIA,
            P_CHARGING_VECTOR,
            P_CHARGING_FUNCTION_ADDRESSES,
            FEATURE_CAPS,
            PRIVACY,
            "Allow",
            "Reason",
            "Retry-After",
            "Unsupported",
            "Warning",
            // RFC 3262 reliable provisionals + RFC 4028 session timers.
            RSEQ,
            REQUIRE,
            SUPPORTED,
            SESSION_EXPIRES,
            MIN_SE
    );

    private ImsSipHeaderNames() {
    }
}
