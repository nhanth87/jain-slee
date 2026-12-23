package com.microjainslee.ra.sipservlet.command;

import java.util.Map;

/**
 * In-dialog re-INVITE (RFC 3261 §14) on either leg — new SDP offer in an
 * existing dialog, with the leg's own CSeq number, route set and remote target.
 * {@code leg == null}: relay opposite to the pending re-INVITE, else the far leg.
 */
public record SendReinvite(String callId, String sdp, Map<String, String> headers, SipLeg leg) implements SipOutboundCommand {

    public SendReinvite {
        sdp = sdp == null ? "" : sdp;
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    public SendReinvite(String callId, String sdp) {
        this(callId, sdp, Map.of(), null);
    }

    public SendReinvite(String callId, String sdp, SipLeg leg) {
        this(callId, sdp, Map.of(), leg);
    }
}
