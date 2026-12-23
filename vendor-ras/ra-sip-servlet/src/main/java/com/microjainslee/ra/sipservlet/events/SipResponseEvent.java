package com.microjainslee.ra.sipservlet.events;

import java.util.List;
import java.util.Map;

/**
 * SIP response event — any 1xx-6xx response to a previous request.
 *
 * <p>{@code cseqMethod} is the method from the response's CSeq header
 * (RFC 3261 §20.16): an application uses it to tell a 200 to INVITE from
 * a 200 to PRACK / UPDATE / BYE. It never changes the response's own
 * status code or body.
 */
public record SipResponseEvent(
    String callId,
    int statusCode,
    String reasonPhrase,
    String sdpBody,              // SDP from 200/1xx (contains remote candidates)
    String contentType,
    String cseqMethod,           // CSeq method this response answers (RFC 3261 §20.16)
    List<String> viaHeaders,
    Map<String, String> extraHeaders
) implements SipEvent {

    public SipResponseEvent {
        extraHeaders = extraHeaders == null ? Map.of() : extraHeaders;
        cseqMethod = cseqMethod == null || cseqMethod.isBlank() ? "INVITE" : cseqMethod;
    }

    /** Legacy callers (pre-CSeq-method): the response was to an INVITE. */
    public SipResponseEvent(String callId, int statusCode, String reasonPhrase,
                            String sdpBody, String contentType, List<String> viaHeaders) {
        this(callId, statusCode, reasonPhrase, sdpBody, contentType, "INVITE", viaHeaders, Map.of());
    }

    /** Legacy callers with relay headers (pre-CSeq-method). */
    public SipResponseEvent(String callId, int statusCode, String reasonPhrase,
                            String sdpBody, String contentType, List<String> viaHeaders,
                            Map<String, String> extraHeaders) {
        this(callId, statusCode, reasonPhrase, sdpBody, contentType, "INVITE",
                viaHeaders, extraHeaders);
    }

    @Override public String method() { return "RESPONSE"; }
    public boolean isSuccess() { return statusCode >= 200 && statusCode < 300; }
    public boolean isFinal() { return statusCode >= 200; }
    public boolean isProvisional() { return statusCode >= 100 && statusCode < 200; }
    /** RFC 3262: reliable provisional responses carry RSeq and Require: 100rel. */
    public boolean isReliableProvisional() {
        return isProvisional() && extraHeaders.containsKey("RSeq");
    }
}
