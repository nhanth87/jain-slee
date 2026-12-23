package com.microjainslee.ra.pfcp;

/**
 * Buffering Action Rule (TS 29.244 §7.5.2.6 Create BAR / §7.5.9.2 Update BAR in a Session
 * Report Response): BAR id, the downlink-data notification delay, and (when buffering)
 * the DL Buffering Duration (§8.2.29, raw timer unit + value octet — Table 7.5.2.6-1 does
 * not list it in Create BAR; it belongs to the §7.5.9.2 Update BAR) and Suggested
 * Buffering Packets Count (§8.2.100). {@code null} = IE absent.
 */
public record PfcpBar(int barId, int downlinkDataNotificationDelay,
        Integer dlBufferingDuration, Integer suggestedBufferingPacketsCount) {
    public PfcpBar(int barId) {
        this(barId, 0);
    }

    public PfcpBar(int barId, int downlinkDataNotificationDelay) {
        this(barId, downlinkDataNotificationDelay, null, null);
    }
}
