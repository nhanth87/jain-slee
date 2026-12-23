package com.microjainslee.ra.pfcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * TS 29.244 §8.2.5 SDF Filter (Figure 8.2.5-1): flag octet 5 (FD/TTC/SPI/FL/BID), spare
 * octet 6, then Flow Description {2-octet length + octets}, ToS Traffic Class (2), Security
 * Parameter Index (4), Flow Label (3, 20-bit) and SDF Filter ID (4). Golden octets are
 * written by hand from the figure.
 */
class PfcpSdfFilterTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void flowDescriptionOnly() {
        PfcpIe ie = PfcpIes.sdfFilter(new PfcpSdfFilter(
                new byte[] {0x01, 0x02, 0x03}, null, null, null, null));
        // FD flag (bit 1) = 0x01, spare octet 6 = 0x00, length 3, then the octets.
        assertArrayEquals(HEX.parseHex("01000003010203"), ie.value());
        assertEquals(new PfcpSdfFilter(new byte[] {0x01, 0x02, 0x03}, null, null, null, null),
                PfcpIes.parseSdfFilter(ie));
    }

    @Test
    void allFieldsGoldenOctets() {
        PfcpSdfFilter f = new PfcpSdfFilter(
                new byte[] {0x41, 0x42},            // Flow Description (2 octets)
                new byte[] {0x1f, (byte) 0xff},     // ToS Traffic Class + mask
                0x01020304L,                        // Security Parameter Index
                0x54321,                            // Flow Label (20-bit)
                0x01020304L);                       // SDF Filter ID
        PfcpIe ie = PfcpIes.sdfFilter(f);
        // Flags FD|TTC|SPI|FL|BID = 0x1f, spare 0x00, then each field in figure order.
        assertArrayEquals(HEX.parseHex(
                "1f00"              // flags, spare
                + "0002" + "4142"   // FD length 2, "AB"
                + "1fff"            // ToS Traffic Class
                + "01020304"        // SPI
                + "054321"          // Flow Label (top 4 bits spare = 0)
                + "01020304"),      // SDF Filter ID
                ie.value());
        assertEquals(f, PfcpIes.parseSdfFilter(ie));
    }

    @Test
    void bidOnlyRoundTrips() {
        // BID (bit 5) = 0x10: SDF Filter ID only, as used by bidirectional SDF filters
        // (§8.2.5, clause 5.2.1A.3).
        PfcpSdfFilter f = new PfcpSdfFilter(null, null, null, null, 0xFFFFFFFFL);
        PfcpIe ie = PfcpIes.sdfFilter(f);
        assertArrayEquals(HEX.parseHex("1000ffffffff"), ie.value());
        assertEquals(f, PfcpIes.parseSdfFilter(ie));
    }

    @Test
    void rejectsMalformedFields() {
        assertThrows(IllegalArgumentException.class, () ->
                new PfcpSdfFilter(null, new byte[] {0x01}, null, null, null), "ToS TC must be 2 octets");
        assertThrows(IllegalArgumentException.class, () ->
                new PfcpSdfFilter(null, null, 0x1_0000_0000L, null, null), "SPI must be 32-bit");
        assertThrows(IllegalArgumentException.class, () ->
                new PfcpSdfFilter(null, null, null, 0x100000, null), "Flow Label must be 20-bit");
        assertThrows(IllegalArgumentException.class, () ->
                new PfcpSdfFilter(null, null, null, null, -1L), "SDF Filter ID must be unsigned");
    }

    @Test
    void truncatedValueFailsVisibly() {
        // FD flag set but no flow-description bytes: must not be silently swallowed.
        PfcpIe truncated = new PfcpIe(PfcpIe.SDF_FILTER, HEX.parseHex("0100"));
        assertThrows(IllegalArgumentException.class, () -> PfcpIes.parseSdfFilter(truncated));
        PfcpIe badLen = new PfcpIe(PfcpIe.SDF_FILTER, HEX.parseHex("010000050102"));
        assertThrows(IllegalArgumentException.class, () -> PfcpIes.parseSdfFilter(badLen));
    }

    @Test
    void absentFieldsAreNull() {
        PfcpSdfFilter f = PfcpIes.parseSdfFilter(PfcpIes.sdfFilter(
                new PfcpSdfFilter(new byte[] {0x01}, null, null, null, null)));
        assertArrayEquals(new byte[] {0x01}, f.flowDescription());
        assertNull(f.tosTrafficClass());
        assertNull(f.securityParameterIndex());
        assertNull(f.flowLabel());
        assertNull(f.sdfFilterId());
    }
}
