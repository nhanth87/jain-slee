package com.microjainslee.ra.gtpv2c;

import java.util.Objects;

public record Gtpv2Ie(int type, int instance, byte[] value) {
    public Gtpv2Ie {
        Objects.requireNonNull(value);
        if (instance < 0 || instance > 15) {
            throw new IllegalArgumentException("IE instance 0–15");
        }
    }

    public static final int IMSI = 1;
    public static final int CAUSE = 2;
    public static final int RECOVERY = 3;
    public static final int APN = 71;
    public static final int EBI = 73;
    /** TS 29.274 §8.13/§8.14 — Protocol Configuration Options (message-level
     *  and nested inside Bearer Context). */
    public static final int PCO = 78;
    public static final int FTEID = 87;
    public static final int BEARER_CONTEXT = 93;
    public static final int CHARGING_ID = 94;
    /** TS 29.274 §8.32 — Bearer Flags (voice bearer / vSRVCC indicators). */
    public static final int BEARER_FLAGS = 97;
    /** TS 29.274 §8.103 — RAN/NAS Cause. */
    public static final int RAN_NAS_CAUSE = 172;
    /** Lab alias — not IE 93 (that is Bearer Context). PAA is {@link #PDN_ADDRESS}. */
    public static final int UE_IP = 80;
    public static final int PDN_ADDRESS = 79;
    public static final int SEQUENCE = 0;
}
