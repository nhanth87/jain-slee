package com.microjainslee.ra.pfcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TS 29.244 Measurement Period (§8.2.42, PERIO trigger §8.2.19), Error Indication Report
 * (§7.5.8.4), Downlink Data Report (§7.5.8.2), the buffering parameters in a BAR
 * (§8.2.29 / §8.2.100) and the Offending IE with its cause values (§8.2.22, §7.6).
 */
class PfcpReportTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void measurementPeriodGoldenOctetsAndRoundTrip() {
        PfcpUrr urr = new PfcpUrr(1, PfcpIe.MM_VOLUME, PfcpIe.UT_PERIO, 0, 0, 300);
        PfcpIe ie = PfcpIes.createUrr(urr);
        PfcpIe mp = PfcpIes.find(PfcpIes.children(ie), PfcpIe.MEASUREMENT_PERIOD);
        // §8.2.42: Measurement Period = unsigned 32-bit seconds (300 = 0x12c).
        assertArrayEquals(HEX.parseHex("0000012c"), mp.value());
        assertEquals(urr, PfcpIes.parseUrr(ie));
    }

    @Test
    void measurementPeriodAbsentWhenZero() {
        PfcpIe ie = PfcpIes.createUrr(new PfcpUrr(1, PfcpIe.MM_VOLUME, PfcpIe.UT_PERIO));
        assertNull(PfcpIes.find(PfcpIes.children(ie), PfcpIe.MEASUREMENT_PERIOD));
        assertEquals(0, PfcpIes.parseUrr(ie).measurementPeriod());
    }

    @Test
    void errorIndicationReportGoldenOctets() throws Exception {
        PfcpFteid remote = new PfcpFteid(0xa001, InetAddress.getByName("192.0.2.16"), 0);
        PfcpIe ie = PfcpIes.errorIndicationReport(List.of(remote));
        // §7.5.8.4: Error Indication Report (99) carries one Remote F-TEID (21, V4 = bit 1).
        assertArrayEquals(HEX.parseHex("00150009010000a001c0000210"), ie.value());
        assertEquals(new PfcpErrorIndicationReport(List.of(remote)),
                PfcpIes.parseErrorIndicationReport(ie));
    }

    @Test
    void downlinkDataReportGoldenOctets() {
        PfcpIe ie = PfcpIes.downlinkDataReport(List.of(1, 2));
        // §7.5.8.2: Downlink Data Report (83) carries PDR IDs (56, 2 octets each, §8.2.36).
        assertArrayEquals(HEX.parseHex("003800020001003800020002"), ie.value());
        assertEquals(new PfcpDownlinkDataReport(List.of(1, 2)),
                PfcpIes.parseDownlinkDataReport(ie));
    }

    @Test
    void createPdrCarriesNoDownlinkDataReportIe() throws Exception {
        // Table 7.5.2.2-1 (Create PDR) has no Downlink Data Report IE — type 83 belongs to
        // the Session Report Request only (Table 7.5.8.2-1). The old code emitted a 1-octet
        // type-83 flag here; a built Create PDR must contain no type-83 IE at all.
        InetAddress ue = InetAddress.getByName("10.64.0.2");
        PfcpPdr pdr = new PfcpPdr((short) 1, 500, PfcpIe.INTERFACE_ACCESS,
                new PfcpFteid(0x01020304, InetAddress.getByName("192.0.2.10"), 0), ue, 1,
                List.of(1), List.of(1), PfcpIes.OHR_GTPU_UDP_IPV4);
        PfcpIe ie = PfcpIes.createPdr(pdr);
        assertEquals(PfcpIe.CREATE_PDR, ie.type());
        assertNull(PfcpIes.find(PfcpIes.children(ie), PfcpIe.DOWNLINK_DATA_REPORT));
        // And the round-trip still reproduces the PDR (no phantom flag to lose).
        PfcpPdr back = PfcpIes.parsePdr(ie);
        assertEquals(pdr.pdrId(), back.pdrId());
        assertEquals(pdr.precedence(), back.precedence());
    }

    @Test
    void sessionReportCarriesGroupedDownlinkDataReport() {
        // §7.5.8.1 + Table 7.5.8.2-1: a Session Report Request for a Downlink Data
        // Notification carries Report Type with the DLDR bit (§8.2.21) plus the grouped
        // Downlink Data Report (83) holding the affected PDR IDs.
        byte[] payload = PfcpCodec.encodeIes(List.of(
                PfcpIes.reportType(PfcpIe.REPORT_TYPE_DLDR),
                PfcpIes.downlinkDataReport(List.of(3))));
        List<PfcpIe> ies = PfcpCodec.decodeIes(payload);
        assertEquals(2, ies.size());
        assertEquals(PfcpIe.REPORT_TYPE, ies.get(0).type());
        assertArrayEquals(new byte[] {PfcpIe.REPORT_TYPE_DLDR}, ies.get(0).value());
        PfcpIe dldr = ies.get(1);
        assertEquals(PfcpIe.DOWNLINK_DATA_REPORT, dldr.type());
        assertEquals(new PfcpDownlinkDataReport(List.of(3)), PfcpIes.parseDownlinkDataReport(dldr));
    }

    @Test
    void barBufferingParametersGoldenOctets() {
        // Table 7.5.2.6-1 (Create BAR) lists Suggested Buffering Packets Count (§8.2.100)
        // but NOT the DL Buffering Duration (§8.2.29): type 47 belongs to the Update BAR
        // in a Session Report Response (Table 7.5.9.2-1). So createBar drops it.
        PfcpBar bar = new PfcpBar(1, 3, PfcpIe.BUFF_UNIT_1MIN | 5, 100);
        PfcpIe ie = PfcpIes.createBar(bar);
        List<PfcpIe> c = PfcpIes.children(ie);
        assertNull(PfcpIes.find(c, PfcpIe.DL_BUFFERING_DURATION));
        // §8.2.100: Suggested Buffering Packets Count = one octet (0..255).
        assertArrayEquals(HEX.parseHex("64"),
                PfcpIes.find(c, PfcpIe.SUGGESTED_BUFFERING_PACKETS_COUNT).value());
        assertEquals(new PfcpBar(1, 3, null, 100), PfcpIes.parseBar(ie));
    }

    @Test
    void updateBarReportResponseCarriesDlBufferingDuration() {
        // Table 7.5.9.2-1: Update BAR in a Session Report Response is type 12 and carries
        // the DL Buffering Duration (§8.2.29: timer unit bits 6-8 + value bits 1-5).
        PfcpBar bar = new PfcpBar(1, 3, PfcpIe.BUFF_UNIT_1MIN | 5, 100);
        PfcpIe ie = PfcpIes.updateBarReportResponse(bar);
        assertEquals(PfcpIe.UPDATE_BAR_REPORT_RESPONSE, ie.type());
        List<PfcpIe> c = PfcpIes.children(ie);
        assertArrayEquals(HEX.parseHex("25"),
                PfcpIes.find(c, PfcpIe.DL_BUFFERING_DURATION).value());
        assertArrayEquals(HEX.parseHex("64"),
                PfcpIes.find(c, PfcpIe.SUGGESTED_BUFFERING_PACKETS_COUNT).value());
        assertEquals(bar, PfcpIes.parseBar(ie));
    }

    @Test
    void barWithoutBufferingParametersKeepsTwoChildren() {
        PfcpIe ie = PfcpIes.createBar(new PfcpBar(1, 3));
        assertEquals(2, PfcpIes.children(ie).size());
        assertEquals(new PfcpBar(1, 3), PfcpIes.parseBar(ie));
    }

    @Test
    void offendingIeGoldenOctetsAndCauseValues() {
        // §8.2.22: Offending IE (40) length 2 = the type of the offending IE (§7.6).
        assertArrayEquals(HEX.parseHex("0038"), PfcpIes.offendingIe(PfcpIe.PDR_ID).value());
        // §8.2.1 cause values a receiver answers with on a faulty/missing mandatory IE.
        assertEquals(66, PfcpIe.CAUSE_MANDATORY_IE_MISSING);
        assertEquals(67, PfcpIe.CAUSE_CONDITIONAL_IE_MISSING);
        assertEquals(68, PfcpIe.CAUSE_INVALID_LENGTH);
        assertEquals(69, PfcpIe.CAUSE_MANDATORY_IE_INCORRECT);
    }

    @Test
    void missingMandatoryIeIsNotSilentlyDropped() {
        // A Create PDR without its mandatory PDR ID (§7.5.2.2) fails visibly, and the
        // application can answer with the Offending IE + "Mandatory IE missing" (§7.6.6).
        PfcpIe badPdr = new PfcpIe(PfcpIe.CREATE_PDR, new byte[0]);
        assertThrows(IllegalArgumentException.class, () -> PfcpIes.parsePdr(badPdr));
        assertArrayEquals(new byte[] {PfcpIe.CAUSE_MANDATORY_IE_MISSING},
                PfcpIes.cause(PfcpIe.CAUSE_MANDATORY_IE_MISSING).value());
        assertArrayEquals(HEX.parseHex("0038"), PfcpIes.offendingIe(PfcpIe.PDR_ID).value());
    }
}
