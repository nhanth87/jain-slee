package com.microjainslee.ra.pfcp;

import java.util.Objects;

/**
 * TS 29.244 Information Element. The four-octet TLV header is a two-octet
 * type followed by a two-octet length (TS 29.244 §8.1.1).
 */
public record PfcpIe(int type, byte[] value) {
    public PfcpIe {
        Objects.requireNonNull(value, "value");
        if (type < 0 || type > 65_535) {
            throw new IllegalArgumentException("IE type must be 0..65535");
        }
        if (value.length > 65_535) {
            throw new IllegalArgumentException("IE value must fit the 16-bit length");
        }
    }

    public static final int CREATE_PDR = 1;
    public static final int PDI = 2;
    public static final int CREATE_FAR = 3;
    public static final int FORWARDING_PARAMETERS = 4;
    public static final int CREATE_URR = 6;
    public static final int CREATE_QER = 7;
    public static final int CREATED_PDR = 8;
    public static final int UPDATE_FAR = 10;
    public static final int UPDATE_FORWARDING_PARAMETERS = 11;
    /** Update URR within PFCP Session Modification Request (TS 29.244 Table 7.5.4.4-1). */
    public static final int UPDATE_URR = 13;
    public static final int UPDATE_QER = 14;
    public static final int REMOVE_PDR = 15;
    public static final int REMOVE_FAR = 16;
    public static final int REMOVE_QER = 18;
    public static final int CAUSE = 19;
    public static final int SOURCE_INTERFACE = 20;
    public static final int F_TEID = 21;
    public static final int NETWORK_INSTANCE = 22;
    /** SDF Filter (TS 29.244 §8.2.5). */
    public static final int SDF_FILTER = 23;
    public static final int GATE_STATUS = 25;
    public static final int MBR = 26;
    public static final int GBR = 27;
    public static final int PRECEDENCE = 29;
    public static final int VOLUME_THRESHOLD = 31;
    public static final int TIME_THRESHOLD = 32;
    public static final int REPORTING_TRIGGERS = 37;
    public static final int REPORT_TYPE = 39;
    public static final int OFFENDING_IE = 40;
    public static final int DESTINATION_INTERFACE = 42;
    public static final int UP_FUNCTION_FEATURES = 43;
    public static final int APPLY_ACTION = 44;
    public static final int DOWNLINK_DATA_NOTIFICATION_DELAY = 46;
    public static final int DL_BUFFERING_DURATION = 47;
    public static final int PFCPSM_REQ_FLAGS = 49;
    public static final int PDR_ID = 56;
    public static final int F_SEID = 57;
    public static final int NODE_ID = 60;
    public static final int MEASUREMENT_METHOD = 62;
    public static final int USAGE_REPORT_TRIGGER = 63;
    public static final int MEASUREMENT_PERIOD = 64;
    public static final int VOLUME_MEASUREMENT = 66;
    public static final int DURATION_MEASUREMENT = 67;
    public static final int QUERY_URR = 77;
    public static final int USAGE_REPORT_SMR = 78;
    public static final int USAGE_REPORT_SDR = 79;
    public static final int USAGE_REPORT_SRR = 80;
    public static final int URR_ID = 81;
    public static final int DOWNLINK_DATA_REPORT = 83;
    public static final int OUTER_HEADER_CREATION = 84;
    public static final int CREATE_BAR = 85;
    /** Update BAR within PFCP Session Report Response (TS 29.244 Table 7.5.9.2-1); the Update BAR of a
     *  Session Modification Request (Table 7.5.4.11-1) is a different grouped IE (type 86). */
    public static final int UPDATE_BAR_REPORT_RESPONSE = 12;
    public static final int BAR_ID = 88;
    public static final int CP_FUNCTION_FEATURES = 89;
    public static final int UE_IP_ADDRESS = 93;
    public static final int OUTER_HEADER_REMOVAL = 95;
    public static final int RECOVERY_TIME_STAMP = 96;
    public static final int ERROR_INDICATION_REPORT = 99;
    public static final int UR_SEQN = 104;
    public static final int FAR_ID = 108;
    public static final int QER_ID = 109;
    /** QoS Flow Identifier (TS 29.244 §8.2.89). */
    public static final int QFI = 124;
    public static final int SUGGESTED_BUFFERING_PACKETS_COUNT = 140;

    /** Source/Destination Interface values (TS 29.244 §8.2.2 / §8.2.24). */
    public static final int INTERFACE_ACCESS = 0;
    public static final int INTERFACE_CORE = 1;
    public static final int INTERFACE_SGI_N6_LAN = 2;
    public static final int INTERFACE_CP_FUNCTION = 3;

    /** Apply Action bits (TS 29.244 §8.2.26). */
    public static final int APPLY_DROP = 1;
    public static final int APPLY_FORW = 2;
    public static final int APPLY_BUFF = 4;
    public static final int APPLY_NOCP = 8;

    /** Measurement Method bits (TS 29.244 §8.2.40). */
    public static final int MM_DURATION = 1;
    public static final int MM_VOLUME = 2;
    public static final int MM_EVENT = 4;

    /** Usage Reporting Trigger bits (TS 29.244 §8.2.19). */
    public static final int UT_PERIO = 1;
    public static final int UT_VOLTH = 2;
    public static final int UT_TIMTH = 4;
    public static final int UT_QUHTI = 8;

    /** Report Type bits (TS 29.244 §8.2.21). */
    public static final int REPORT_TYPE_DLDR = 1;
    public static final int REPORT_TYPE_USAR = 2;
    public static final int REPORT_TYPE_ERIR = 4;

    /** Volume Measurement/Threshold flags (TS 29.244 §8.2.44 / §8.2.13). */
    public static final int VM_TOVOL = 1;
    public static final int VM_ULVOL = 2;
    public static final int VM_DLVOL = 4;

    /** PFCPSMReq-Flags (TS 29.244 §8.2.31), octet 5. */
    public static final int SMFLAG_DROBU = 1;
    public static final int SMFLAG_SNDEM = 2;
    public static final int SMFLAG_QAURR = 4;

    /** DL Buffering Duration timer units (TS 29.244 §8.2.29), bits 6-8 of octet 5. */
    public static final int BUFF_UNIT_2S = 0x00;
    public static final int BUFF_UNIT_1MIN = 0x20;
    public static final int BUFF_UNIT_10MIN = 0x40;
    public static final int BUFF_UNIT_1H = 0x60;
    public static final int BUFF_UNIT_10H = 0x80;
    public static final int BUFF_UNIT_INFINITE = 0xE0;

    /** Cause values (TS 29.244 §8.2.1). */
    public static final int CAUSE_REQUEST_ACCEPTED = 1;
    public static final int CAUSE_REQUEST_REJECTED = 64;
    public static final int CAUSE_SESSION_CONTEXT_NOT_FOUND = 65;
    public static final int CAUSE_MANDATORY_IE_MISSING = 66;
    public static final int CAUSE_CONDITIONAL_IE_MISSING = 67;
    public static final int CAUSE_INVALID_LENGTH = 68;
    public static final int CAUSE_MANDATORY_IE_INCORRECT = 69;
}
