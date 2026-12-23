package com.microjainslee.ra.sipservlet.command;

/** {@code leg == null}: relay to the side opposite to the pending request of this method, else the far leg.
 * In-dialog INFO (RFC 6086) — DTMF / ISUP / mid-dialog signaling on either leg. */
public record SendInfo(
        String callId,
        String contentType,
        String body,
        SipLeg leg
) implements SipOutboundCommand {

    public SendInfo {
        contentType = contentType == null || contentType.isBlank() ? "text/plain" : contentType;
        body = body == null ? "" : body;
    }

    public SendInfo(String callId, String contentType, String body) {
        this(callId, contentType, body, null);
    }
}
