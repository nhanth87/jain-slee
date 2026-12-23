package com.microjainslee.ra.sipservlet.command;

import java.util.Map;

/** {@code leg == null}: relay to the side opposite to the pending request of this method, else the far leg.
 * In-dialog UPDATE (RFC 3311) — change session parameters before/after the answer. */
public record SendUpdate(
        String callId,
        String sdp,
        Map<String, String> headers,
        SipLeg leg
) implements SipOutboundCommand {

    public SendUpdate {
        sdp = sdp == null ? "" : sdp;
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    public SendUpdate(String callId, String sdp) {
        this(callId, sdp, Map.of(), null);
    }

    public SendUpdate(String callId, String sdp, Map<String, String> headers) {
        this(callId, sdp, headers, null);
    }

    public SendUpdate(String callId, String sdp, SipLeg leg) {
        this(callId, sdp, Map.of(), leg);
    }
}
