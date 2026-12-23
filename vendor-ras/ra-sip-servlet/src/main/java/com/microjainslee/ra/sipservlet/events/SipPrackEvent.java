package com.microjainslee.ra.sipservlet.events;

/** SIP PRACK — RFC 3262 Provisional Response Acknowledgement. */
public record SipPrackEvent(
    String callId,
    String rackNumber,       // RSeq from the reliable 1xx response
    String rackMethod,       // method answered by that 1xx (INVITE, UPDATE)
    String sdpBody           // answer SDP carried in the PRACK (RFC 3262 §5)
) implements SipEvent {

    public SipPrackEvent {
        rackNumber = rackNumber == null ? "0" : rackNumber;
        rackMethod = rackMethod == null || rackMethod.isBlank() ? "INVITE" : rackMethod;
        sdpBody = sdpBody == null ? "" : sdpBody;
    }

    /** Legacy callers (no SDP in the PRACK). */
    public SipPrackEvent(String callId, String rackNumber, String rackMethod) {
        this(callId, rackNumber, rackMethod, "");
    }

    @Override public String method() { return "PRACK"; }

    /** RAck header value: {@code <RSeq> <CSeq> <method>} (RFC 3262 §20.36). */
    public String raAckValue(long answeredCseq) {
        return rackNumber + " " + answeredCseq + " " + rackMethod;
    }
}
