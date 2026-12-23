package com.microjainslee.ra.pfcp;

/**
 * PFCPSMReq-Flags (TS 29.244 §8.2.31): flags applicable to a PFCP Session Modification
 * Request. {@code sendEndMarker} is the SNDEM flag (§5.3.2): when set, the UP function
 * constructs and sends End Marker packets toward the old F-TEID of the downstream node
 * when switching to the new F-TEID in the Outer Header Creation of an updated FAR.
 */
public record PfcpSmReqFlags(boolean dropBuffered, boolean sendEndMarker, boolean queryAllUrrs) {

    public static PfcpSmReqFlags none() {
        return new PfcpSmReqFlags(false, false, false);
    }
}
