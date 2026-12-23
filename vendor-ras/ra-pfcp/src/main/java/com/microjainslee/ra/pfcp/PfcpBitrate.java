package com.microjainslee.ra.pfcp;

/**
 * Uplink/downlink bit rate in kilobits per second (1 kbps = 1000 bps), as carried by the
 * MBR and GBR IEs (TS 29.244 §8.2.8 / §8.2.9, aligned on TS 29.274). Both fields are
 * unsigned 40-bit integers on the wire.
 */
public record PfcpBitrate(long ulKbps, long dlKbps) {
    public PfcpBitrate {
        if (ulKbps < 0 || dlKbps < 0) {
            throw new IllegalArgumentException("bit rates must be >= 0");
        }
    }
}
