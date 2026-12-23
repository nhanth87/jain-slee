package com.microjainslee.ra.sipservlet.events;

import java.util.List;

/**
 * SIP REGISTER event - UA registration request.
 *
 * <p>{@code expires} is the <em>requested</em> expiration interval resolved as the registrar does in
 * RFC 3261 §10.3 step 7: the Contact {@code expires} parameter first, then the {@code Expires} header
 * field, then the local default. {@code expiresSource} names which value was used
 * ({@link #EXPIRES_FROM_CONTACT}, {@link #EXPIRES_FROM_HEADER}, {@link #EXPIRES_FROM_DEFAULT}), and
 * {@code contactExpires} / {@code expiresHeader} carry the two raw values ({@code null} when absent)
 * so a registrar SBB can apply its own minimum (423 / Min-Expires, RFC 3261 §10.3 step 7).
 *
 * <p>The IMS inputs are delivered exactly as received (TS 24.229 §5.2.2.1): the {@code Require} /
 * {@code Proxy-Require} option tags, every {@code Security-Client} / {@code Security-Verify} value,
 * the Authorization {@code integrity-protected} parameter (RFC 3329 §2.2) and
 * {@code P-Visited-Network-ID} when present. The RA never decides the security agreement; the
 * P-CSCF SBB selects it and rewrites {@code integrity-protected} on the outbound REGISTER
 * ({@code SendRegister.integrityProtected}).
 *
 * <p>{@code receivedHost} / {@code receivedPort} / {@code receivedTransport} are the packet source
 * (RFC 3261 §18.2.1 {@code received} / {@code rport}), separate from the Contact the UE claims.
 */
public record SipRegisterEvent(
    String callId,
    String fromUri,
    String toUri,
    String contactUri,
    int expires,
    String authorization,
    String pathHeader,
    String receivedHost,
    Integer receivedPort,
    String receivedTransport,
    List<String> requireOptionTags,
    List<String> proxyRequireOptionTags,
    List<String> securityClient,
    List<String> securityVerify,
    String integrityProtected,
    String pVisitedNetworkId,
    Integer contactExpires,
    Integer expiresHeader,
    String expiresSource
) implements SipEvent {

    /** {@code expires} came from the Contact header field {@code expires} parameter (RFC 3261 §10.3 step 7). */
    public static final String EXPIRES_FROM_CONTACT = "contact";
    /** {@code expires} came from the {@code Expires} header field (RFC 3261 §10.3 step 7). */
    public static final String EXPIRES_FROM_HEADER = "expires";
    /** {@code expires} is the local default; neither value was present (RFC 3261 §10.3 step 7). */
    public static final String EXPIRES_FROM_DEFAULT = "default";
    /** Compatibility constructors that get only a number: the source is unknown. */
    public static final String EXPIRES_UNSPECIFIED = "unspecified";

    public SipRegisterEvent {
        requireOptionTags = copyList(requireOptionTags);
        proxyRequireOptionTags = copyList(proxyRequireOptionTags);
        securityClient = copyList(securityClient);
        securityVerify = copyList(securityVerify);
        expiresSource = expiresSource == null || expiresSource.isBlank()
                ? EXPIRES_UNSPECIFIED : expiresSource;
    }

    public SipRegisterEvent(String callId, String fromUri, String toUri, String contactUri, int expires) {
        this(callId, fromUri, toUri, contactUri, expires, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
    }

    /** Compact constructor used by Digest/AKA tests (no transport source). */
    public SipRegisterEvent(String callId, String fromUri, String toUri, String contactUri, int expires,
                            String authorization, String pathHeader) {
        this(callId, fromUri, toUri, contactUri, expires, authorization, pathHeader, null, null, null,
                null, null, null, null, null, null, null, null, null);
    }

    /** Pre-IMS-surface constructor (transport source, no IMS inputs). */
    public SipRegisterEvent(String callId, String fromUri, String toUri, String contactUri, int expires,
                            String authorization, String pathHeader, String receivedHost,
                            Integer receivedPort, String receivedTransport) {
        this(callId, fromUri, toUri, contactUri, expires, authorization, pathHeader, receivedHost,
                receivedPort, receivedTransport, null, null, null, null, null, null, null, null, null);
    }

    @Override public String method() { return "REGISTER"; }

    public boolean hasReceivedFlow() {
        return receivedHost != null && !receivedHost.isBlank();
    }

    /** RFC 3261 §20.32: does the request's {@code Require} list contain the option tag? */
    public boolean hasRequire(String optionTag) {
        return containsIgnoreCase(requireOptionTags, optionTag);
    }

    /** RFC 3261 §20.29: does the request's {@code Proxy-Require} list contain the option tag? */
    public boolean hasProxyRequire(String optionTag) {
        return containsIgnoreCase(proxyRequireOptionTags, optionTag);
    }

    /** RFC 3329 §2.2: the Authorization {@code integrity-protected} parameter, or {@code null}. */
    public boolean hasIntegrityProtected() {
        return integrityProtected != null && !integrityProtected.isBlank();
    }

    private static boolean containsIgnoreCase(List<String> values, String wanted) {
        if (wanted == null) {
            return false;
        }
        for (String value : values) {
            if (value.equalsIgnoreCase(wanted)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> copyList(List<String> src) {
        return src == null || src.isEmpty() ? List.of() : List.copyOf(src);
    }
}
