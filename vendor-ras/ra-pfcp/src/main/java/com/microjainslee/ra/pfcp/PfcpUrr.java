package com.microjainslee.ra.pfcp;

/**
 * Usage Reporting Rule (TS 29.244 §7.5.2.4 Create URR). Measurement Method bits are
 * {@link PfcpIe#MM_DURATION} / {@link PfcpIe#MM_VOLUME} / {@link PfcpIe#MM_EVENT};
 * Reporting Trigger bits are {@link PfcpIe#UT_PERIO} / {@link PfcpIe#UT_VOLTH} /
 * {@link PfcpIe#UT_TIMTH} / {@link PfcpIe#UT_QUHTI}. Thresholds of {@code 0}
 * mean the threshold IE is absent on the wire; {@code measurementPeriod} of 0 means the
 * Measurement Period IE (§8.2.42, periodic reporting) is absent.
 */
public record PfcpUrr(int urrId, int measurementMethod, int reportingTriggers,
        long volumeThresholdBytes, int timeThresholdSeconds, int measurementPeriod) {

    public PfcpUrr {
        if (measurementPeriod < 0) {
            throw new IllegalArgumentException("measurementPeriod must be >= 0");
        }
    }

    public PfcpUrr(int urrId) {
        this(urrId, PfcpIe.MM_VOLUME, 0, 0, 0);
    }

    /** Back-compat constructor: no thresholds. */
    public PfcpUrr(int urrId, int measurementMethod, int reportingTriggers) {
        this(urrId, measurementMethod, reportingTriggers, 0, 0);
    }

    public PfcpUrr(int urrId, int measurementMethod, int reportingTriggers,
            long volumeThresholdBytes, int timeThresholdSeconds) {
        this(urrId, measurementMethod, reportingTriggers, volumeThresholdBytes,
                timeThresholdSeconds, 0);
    }
}
