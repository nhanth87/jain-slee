package com.microjainslee.ra.pfcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** TS 29.244 usage reporting: Usage Report codec, Create URR thresholds, Query URR. */
class PfcpUsageReportTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void usageReportsRoundTripWithUlDlSplitAndTriggerBits() {
        List<PfcpUsageReport> reports = List.of(
                new PfcpUsageReport(1, PfcpIe.UT_PERIO, 100L, 200L, 30),
                new PfcpUsageReport(2, PfcpIe.UT_VOLTH, 0L, 5_000_000_000L, 0),
                new PfcpUsageReport(3, PfcpIe.UT_TIMTH | PfcpIe.UT_QUHTI, 4096L, 0L, 600));

        List<PfcpUsageReport> back = PfcpCodec.decodeUsageReports(
                PfcpCodec.encodeUsageReports(reports));

        assertEquals(reports, back, "reports survive round-trip");
        assertEquals(5_000_000_000L, back.get(1).downlinkVolume(), "u64 DL volume survives");
        assertEquals(PfcpIe.UT_TIMTH | PfcpIe.UT_QUHTI, back.get(2).usageReportTrigger());
    }

    @Test
    void usageReportWireLayoutIsGroupedSrr() {
        byte[] payload = PfcpCodec.encodeUsageReports(List.of(
                new PfcpUsageReport(1, PfcpIe.UT_VOLTH, 1L, 2L, 3)));

        List<PfcpIe> outer = PfcpCodec.decodeIes(payload);
        // §7.5.8.1: Report Type (USAR) is mandatory in a Session Report Request.
        assertEquals(2, outer.size());
        assertEquals(PfcpIe.REPORT_TYPE, outer.get(0).type());
        assertArrayEquals(new byte[] {PfcpIe.REPORT_TYPE_USAR}, outer.get(0).value());
        assertEquals(PfcpIe.USAGE_REPORT_SRR, outer.get(1).type());

        // §7.5.8.3: URR ID, UR-SEQN, Usage Report Trigger (M), then measurements.
        List<PfcpIe> group = PfcpIes.children(outer.get(1));
        assertEquals(5, group.size());
        assertEquals(PfcpIe.URR_ID, group.get(0).type());
        assertEquals(PfcpIe.UR_SEQN, group.get(1).type());
        assertEquals(PfcpIe.USAGE_REPORT_TRIGGER, group.get(2).type());
        // §8.2.41: octet 5 bit 2 = VOLTH.
        assertArrayEquals(new byte[] {0x02, 0x00, 0x00}, group.get(2).value());
        assertEquals(PfcpIe.VOLUME_MEASUREMENT, group.get(3).type());
        assertEquals(PfcpIe.DURATION_MEASUREMENT, group.get(4).type());

        byte[] volume = group.get(3).value();
        assertEquals((byte) (PfcpIe.VM_ULVOL | PfcpIe.VM_DLVOL), volume[0], "ULVOL|DLVOL flags");
        assertEquals(17, volume.length, "flags + UL u64 + DL u64");
    }

    @Test
    void decodeUsageReportsIgnoresForeignIesAndEmpty() {
        PfcpUsageReport report = new PfcpUsageReport(4, PfcpIe.UT_PERIO, 10L, 20L, 5);
        List<PfcpIe> mixed = new ArrayList<>();
        mixed.add(PfcpIes.cause(PfcpIe.CAUSE_REQUEST_ACCEPTED));
        mixed.addAll(PfcpCodec.decodeIes(PfcpCodec.encodeUsageReports(List.of(report))));

        assertEquals(List.of(report), PfcpCodec.decodeUsageReports(PfcpCodec.encodeIes(mixed)));
        assertTrue(PfcpCodec.decodeUsageReports(new byte[0]).isEmpty());
        assertTrue(PfcpCodec.decodeUsageReports(null).isEmpty());
    }

    @Test
    void hasQueryUrrTrueAndFalse() {
        byte[] withQuery = PfcpCodec.encodeIes(List.of(PfcpIes.queryUrr(2)));
        assertTrue(PfcpCodec.hasQueryUrr(withQuery));
        List<PfcpIe> queryChildren = PfcpIes.children(PfcpCodec.decodeIes(withQuery).get(0));
        assertEquals(PfcpIe.URR_ID, queryChildren.get(0).type(), "Query URR carries URR ID");

        byte[] reportsOnly = PfcpCodec.encodeUsageReports(List.of(
                new PfcpUsageReport(1, PfcpIe.UT_PERIO, 1L, 1L, 1)));
        assertFalse(PfcpCodec.hasQueryUrr(reportsOnly));
        assertFalse(PfcpCodec.hasQueryUrr(new byte[0]));
        assertFalse(PfcpCodec.hasQueryUrr(null));
    }

    @Test
    void createUrrThresholdsRoundTrip() {
        PfcpUrr urr = new PfcpUrr(5, PfcpIe.MM_VOLUME | PfcpIe.MM_DURATION,
                PfcpIe.UT_VOLTH | PfcpIe.UT_TIMTH, 2_000_000_000L, 7200);
        assertEquals(urr, PfcpIes.parseUrr(PfcpIes.createUrr(urr)));

        PfcpUrr noThresholds = PfcpIes.parseUrr(PfcpIes.createUrr(new PfcpUrr(6)));
        assertEquals(0, noThresholds.volumeThresholdBytes(), "absent threshold = 0");
        assertEquals(0, noThresholds.timeThresholdSeconds(), "absent threshold = 0");
    }

    @Test
    void urrBackCompatConstructors() {
        PfcpUrr simple = new PfcpUrr(5);
        assertEquals(5, simple.urrId());
        assertEquals(PfcpIe.MM_VOLUME, simple.measurementMethod());
        assertEquals(0, simple.reportingTriggers());
        assertEquals(0, simple.volumeThresholdBytes());
        assertEquals(0, simple.timeThresholdSeconds());

        PfcpUrr legacy = new PfcpUrr(6, PfcpIe.MM_DURATION, PfcpIe.UT_PERIO);
        assertEquals(PfcpIe.MM_DURATION, legacy.measurementMethod());
        assertEquals(PfcpIe.UT_PERIO, legacy.reportingTriggers());
        assertEquals(0, legacy.volumeThresholdBytes());
        assertEquals(0, legacy.timeThresholdSeconds());
    }

    @Test
    void usageReportRejectsNegativeFields() {
        assertThrows(IllegalArgumentException.class, () -> new PfcpUsageReport(-1, 0, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new PfcpUsageReport(1, -1, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new PfcpUsageReport(1, 0, -1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new PfcpUsageReport(1, 0, 0, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> new PfcpUsageReport(1, 0, 0, 0, -1));
    }

    @Test
    void updateUrrGoldenOctets() {
        // §7.5.4.4 (Table 7.5.4.4-1): Update URR (13) carries URR ID (M) then only the IEs
        // that change: Measurement Method (62), Reporting Triggers (37), Measurement Period
        // (64), Volume Threshold (31), Time Threshold (32).
        PfcpIe ie = PfcpIes.updateUrr(7, PfcpIe.MM_VOLUME, PfcpIe.UT_PERIO, 300, 1_000_000L, 3600);
        assertEquals(PfcpIe.UPDATE_URR, ie.type());
        assertArrayEquals(HEX.parseHex(
                "0051000400000007"                  // URR ID (81) = 7
                + "003e000102"                      // Measurement Method (62) = VOLUME (bit 2)
                + "002500020100"                    // Reporting Triggers (37): octet 5 PERIO
                + "004000040000012c"                // Measurement Period (64) = 300 s
                + "001f00090100000000000f4240"      // Volume Threshold (31): TOVOL + 1 000 000
                + "0020000400000e10"),              // Time Threshold (32) = 3600 s
                ie.value());
    }

    @Test
    void updateUrrOmitsUnchangedIes() {
        // §7.5.4.4: IEs that need no change are absent; a null argument leaves them out.
        PfcpIe ie = PfcpIes.updateUrr(7, PfcpIe.MM_VOLUME, null, null, null, null);
        List<PfcpIe> c = PfcpIes.children(ie);
        assertEquals(2, c.size(), "URR ID + Measurement Method only");
        assertEquals(PfcpIe.URR_ID, c.get(0).type());
        assertEquals(PfcpIe.MEASUREMENT_METHOD, c.get(1).type());
        assertNull(PfcpIes.find(c, PfcpIe.REPORTING_TRIGGERS));
        assertNull(PfcpIes.find(c, PfcpIe.MEASUREMENT_PERIOD));
        assertNull(PfcpIes.find(c, PfcpIe.VOLUME_THRESHOLD));
        assertNull(PfcpIes.find(c, PfcpIe.TIME_THRESHOLD));
    }
}