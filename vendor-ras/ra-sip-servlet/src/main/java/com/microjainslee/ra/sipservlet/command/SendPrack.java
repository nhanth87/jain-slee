package com.microjainslee.ra.sipservlet.command;

/**
 * Send a PRACK in the dialog (RFC 3262 §5) on the far leg, acknowledging the
 * reliable provisional response recorded for this Call-ID. The RA supplies
 * the RAck (RSeq / CSeq / method) from that response; the application only
 * provides the answer SDP, if any. {@code rseq} selects the response when several are
 * outstanding (the RSeq of the PRACK being relayed); {@code null} takes the newest.
 */
public record SendPrack(String callId, String sdp, Long rseq) implements SipOutboundCommand {

    public SendPrack {
        sdp = sdp == null ? "" : sdp;
    }

    public SendPrack(String callId) {
        this(callId, "", null);
    }

    public SendPrack(String callId, String sdp) {
        this(callId, sdp, null);
    }
}
