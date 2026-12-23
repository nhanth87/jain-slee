package com.microjainslee.ra.gtpv2c;

/** TS 29.274 message types used by SGW-C / PGW-C. */
public enum Gtpv2MessageType {
    UNKNOWN(0),
    ECHO_REQUEST(1),
    ECHO_RESPONSE(2),
    VERSION_NOT_SUPPORTED(3),
    CREATE_SESSION_REQUEST(32),
    CREATE_SESSION_RESPONSE(33),
    MODIFY_BEARER_REQUEST(34),
    MODIFY_BEARER_RESPONSE(35),
    DELETE_SESSION_REQUEST(36),
    DELETE_SESSION_RESPONSE(37),
    /**
     * TS 29.274 Table 6.1-1 "Messages without explicit response" (see also clause 4.2.5):
     * a Command (66) is always an initial message and has no response message — it is answered
     * only by a Failure Indication (67) when no bearer could be deleted, and 67 itself has no
     * reply. Neither arms a T3-RESPONSE timer (clause 7.6).
     */
    DELETE_BEARER_COMMAND(66),
    DELETE_BEARER_FAILURE_INDICATION(67),
    CREATE_BEARER_REQUEST(95),
    CREATE_BEARER_RESPONSE(96),
    UPDATE_BEARER_REQUEST(97),
    UPDATE_BEARER_RESPONSE(98),
    DELETE_BEARER_REQUEST(99),
    DELETE_BEARER_RESPONSE(100),
    RELEASE_ACCESS_BEARERS_REQUEST(170),
    RELEASE_ACCESS_BEARERS_RESPONSE(171),
    DOWNLINK_DATA_NOTIFICATION(176),
    DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE(177);

    public final int code;

    Gtpv2MessageType(int code) {
        this.code = code;
    }

    /**
     * TS 29.274 §5.4/§5.5.1: only Echo and Version Not Supported carry T=0 (no header TEID);
     * every other EPC message — including the "without explicit response" Delete Bearer
     * Command (66) and Failure Indication (67) — sets T=1 and carries the TEID.
     */
    public boolean teidInHeader() {
        return switch (this) {
            case UNKNOWN, ECHO_REQUEST, ECHO_RESPONSE, VERSION_NOT_SUPPORTED -> false;
            default -> true;
        };
    }

    /**
     * Outbound T3/N3 (T3-RESPONSE, clause 7.6) applies to these only — messages for which a
     * reply is expected. Even/odd is not a detector: Echo Request=1 is odd, Create Bearer
     * Request=95 is odd, while Create Session Request=32 is even. The Delete Bearer Command
     * (66) and Failure Indication (67) are grouped as "messages without explicit response"
     * (Table 6.1-1): the Command's only answer is a Failure Indication (67), which is itself a
     * Triggered message without a reply (clause 4.2.5). Neither is a T3 request here.
     */
    public boolean isRequest() {
        return switch (this) {
            case ECHO_REQUEST,
                    CREATE_SESSION_REQUEST,
                    MODIFY_BEARER_REQUEST,
                    DELETE_SESSION_REQUEST,
                    CREATE_BEARER_REQUEST,
                    UPDATE_BEARER_REQUEST,
                    DELETE_BEARER_REQUEST,
                    RELEASE_ACCESS_BEARERS_REQUEST,
                    DOWNLINK_DATA_NOTIFICATION -> true;
            default -> false;
        };
    }

    /** Matching reply to a request we sent — cancels T3. Never retransmitted. A Failure
     *  Indication (67) is a triggered message with no reply (clause 4.2.5), not a response, so
     *  it is excluded here and cancels no outstanding T3-RESPONSE. */
    public boolean isResponse() {
        return switch (this) {
            case ECHO_RESPONSE,
                    VERSION_NOT_SUPPORTED,
                    CREATE_SESSION_RESPONSE,
                    MODIFY_BEARER_RESPONSE,
                    DELETE_SESSION_RESPONSE,
                    CREATE_BEARER_RESPONSE,
                    UPDATE_BEARER_RESPONSE,
                    DELETE_BEARER_RESPONSE,
                    RELEASE_ACCESS_BEARERS_RESPONSE,
                    DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE -> true;
            default -> false;
        };
    }

    public static Gtpv2MessageType of(int code) {
        for (Gtpv2MessageType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        return UNKNOWN;
    }
}
