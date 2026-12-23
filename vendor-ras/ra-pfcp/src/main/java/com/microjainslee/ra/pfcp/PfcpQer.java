package com.microjainslee.ra.pfcp;

/**
 * QoS Enforcement Rule (TS 29.244 §7.5.2.5 Create QER). Gate Status: bit 0 = UL open,
 * bit 1 = DL open (both set = 3). {@code mbr} / {@code gbr} carry the Maximum Bitrate
 * (§8.2.8, APN-AMBR / Session-AMBR / bearer MBR) and Guaranteed Bitrate (§8.2.9) when an
 * enforcement action applies; {@code qfi} carries the QoS Flow Identifier (§8.2.89) for
 * 5GC. {@code null} = IE absent.
 */
public record PfcpQer(int qerId, int gateStatus, PfcpBitrate mbr, PfcpBitrate gbr, Integer qfi) {
    public PfcpQer {
        if (qerId < 0) {
            throw new IllegalArgumentException("qerId must be >= 0");
        }
        if (qfi != null && (qfi < 0 || qfi > 63)) {
            throw new IllegalArgumentException("qfi must be a 6-bit value (0..63)");
        }
    }

    public PfcpQer(int qerId) {
        this(qerId, 3);
    }

    public PfcpQer(int qerId, int gateStatus) {
        this(qerId, gateStatus, null, null, null);
    }

    public PfcpQer(int qerId, int gateStatus, PfcpBitrate mbr, PfcpBitrate gbr) {
        this(qerId, gateStatus, mbr, gbr, null);
    }
}
