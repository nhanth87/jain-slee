package com.microjainslee.ra.sipservlet.command;

import java.util.Map;

/**
 * Send a SIP response (1xx-6xx) back to the originator.
 *
 * <p>{@code sdp} lets an application put an offer/answer in a provisional
 * response (183 Session Progress — RFC 3261 §13.2.1, RFC 3262 reliable
 * provisionals). {@code headers} relays hop-by-hop-whitelisted values such
 * as RSeq / Require / P-headers / Session-Expires (RFC 3262, RFC 4028).
 * {@code cseqMethod} names the pending request this answers (INVITE, PRACK, UPDATE ...); {@code null} answers
 * the last request if it is unanswered, else the pending INVITE.
 */
public record SendResponse(
        String callId,
        int statusCode,
        String reason,
        Map<String, String> headers,
        String sdp,
        String cseqMethod
) implements SipOutboundCommand {

    public SendResponse {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        sdp = sdp == null ? "" : sdp;
    }

    public SendResponse(String callId, int statusCode, String reason, Map<String, String> headers, String sdp) {
        this(callId, statusCode, reason, headers, sdp, null);
    }

    /** Relay a response of one leg to the request it answers on the other: status, headers, SDP and method. */
    public static SendResponse relay(com.microjainslee.ra.sipservlet.events.SipResponseEvent e) {
        return new SendResponse(e.callId(), e.statusCode(), e.reasonPhrase(), e.extraHeaders(), e.sdpBody(),
                e.cseqMethod());
    }

    /** Legacy: no headers, no body. */
    public SendResponse(String callId, int statusCode, String reason) {
        this(callId, statusCode, reason, Map.of(), "");
    }

    /** Legacy: headers, no body. */
    public SendResponse(String callId, int statusCode, String reason, Map<String, String> headers) {
        this(callId, statusCode, reason, headers, "");
    }

    /** Body, no headers. */
    public SendResponse(String callId, int statusCode, String reason, String sdp) {
        this(callId, statusCode, reason, Map.of(), sdp);
    }

    public static SendResponse of(String callId, int statusCode, String reason) {
        return new SendResponse(callId, statusCode, reason);
    }

    public static SendResponse withHeaders(String callId, int statusCode, String reason,
                                           Map<String, String> headers) {
        return new SendResponse(callId, statusCode, reason, headers);
    }

    public static SendResponse withSdp(String callId, int statusCode, String reason, String sdp) {
        return new SendResponse(callId, statusCode, reason, Map.of(), sdp);
    }

    public static SendResponse withSdpAndHeaders(String callId, int statusCode, String reason,
                                                 String sdp, Map<String, String> headers) {
        return new SendResponse(callId, statusCode, reason, headers, sdp);
    }
}
