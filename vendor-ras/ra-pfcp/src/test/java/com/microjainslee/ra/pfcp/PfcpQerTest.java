package com.microjainslee.ra.pfcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TS 29.244 QER: Create/Update/Remove QER with MBR/GBR (§7.5.2.5, §7.5.4.5, §7.5.4.9,
 * §8.2.8, §8.2.9) carried through the session state. Golden octets are written by hand
 * from the figures in §8.
 */
class PfcpQerTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void createQerGoldenOctetsWithMbrGbr() {
        PfcpQer qer = new PfcpQer(1, 3, new PfcpBitrate(1000, 2000), new PfcpBitrate(500, 1000));
        assertArrayEquals(HEX.parseHex(
                "006d000400000001"                        // QER ID (109) len 4 = 1
                + "0019000100"                           // Gate Status (25) len 1 = open/open (§8.2.7: 0 = open)
                + "001a000a" + "00000003e8" + "00000007d0"   // MBR (26): UL 1000 kbps, DL 2000 kbps (§8.2.8, 5 octets each)
                + "001b000a" + "00000001f4" + "00000003e8"),  // GBR (27): UL 500 kbps, DL 1000 kbps (§8.2.9)
                PfcpIes.createQer(qer).value());
        assertEquals(qer, PfcpIes.parseQer(PfcpIes.createQer(qer)));
    }

    @Test
    void updateQerGoldenOctets() {
        PfcpIe ie = PfcpIes.updateQer(1, 1, new PfcpBitrate(1000, 2000), null);
        assertArrayEquals(HEX.parseHex(
                "006d000400000001"                        // QER ID (109)
                + "0019000101"                           // Gate Status: UL open, DL closed → 0x01
                + "001a000a" + "00000003e8" + "00000007d0"),  // MBR only; GBR absent
                ie.value());
        PfcpQer upd = PfcpIes.parseUpdateQer(ie);
        assertEquals(1, upd.qerId());
        assertEquals(new PfcpBitrate(1000, 2000), upd.mbr());
        assertNull(upd.gbr());
    }

    @Test
    void removeQerGoldenOctets() {
        assertArrayEquals(HEX.parseHex("006d000400000001"), PfcpIes.removeQer(1).value());
        assertEquals(1, PfcpIes.parseRemovedQerId(PfcpIes.removeQer(1)));
    }

    @Test
    void qerReachesSessionStateAndUpdates() {
        PfcpQer create = new PfcpQer(1, 3, new PfcpBitrate(1000, 2000), null);
        PfcpSessionState st = PfcpSessionState.empty().apply(List.of(PfcpIes.createQer(create)));
        assertEquals(create, st.qers().get(1));

        // §7.5.4.5 NOTE 1: IEs that need no change are absent and keep their previous values.
        PfcpSessionState modified = st.apply(List.of(
                PfcpIes.updateQer(1, null, new PfcpBitrate(999, 1999), null)));
        PfcpQer q = modified.qers().get(1);
        assertEquals(3, q.gateStatus(), "gate unchanged when the Gate Status IE is absent");
        assertEquals(new PfcpBitrate(999, 1999), q.mbr());
        assertNull(q.gbr());

        PfcpSessionState removed = modified.apply(List.of(PfcpIes.removeQer(1)));
        assertTrue(removed.qers().isEmpty());

        assertThrows(PfcpSessionState.RuleNotFound.class,
                () -> st.apply(List.of(PfcpIes.updateQer(9, null, null, null))));
        assertThrows(PfcpSessionState.RuleNotFound.class,
                () -> st.apply(List.of(PfcpIes.removeQer(9))));
    }

    @Test
    void mbrGbrKeep40BitUnsignedValues() {
        // Values beyond 32 bits must survive (each field is 5 octets / 40 bits, §8.2.8).
        PfcpBitrate big = new PfcpBitrate(0x7FFFFFFFFFL, 0x123456789AL);
        assertEquals(new PfcpBitrate(0x7FFFFFFFFFL, 0x123456789AL),
                PfcpIes.parseQer(PfcpIes.createQer(new PfcpQer(2, 3, big, null))).mbr());
        assertArrayEquals(HEX.parseHex("7fffffffff123456789a"), PfcpIes.mbr(big).value());
    }

    @Test
    void createQerGoldenOctetsWithQfi() {
        // §8.2.89: QFI (124) is the QoS flow identifier in the low 6 bits of octet 5.
        PfcpQer qer = new PfcpQer(1, 3, null, null, 5);
        assertArrayEquals(HEX.parseHex(
                "006d000400000001"   // QER ID (109)
                + "0019000100"       // Gate Status (25): open/open
                + "007c000105"),     // QFI (124): 5
                PfcpIes.createQer(qer).value());
        assertEquals(qer, PfcpIes.parseQer(PfcpIes.createQer(qer)));
    }

    @Test
    void updateQerGoldenOctetsWithQfi() {
        // §7.5.4.5: QER ID (M), then only the QFI that needs to change.
        PfcpIe ie = PfcpIes.updateQer(1, null, null, null, 9);
        assertArrayEquals(HEX.parseHex(
                "006d000400000001"   // QER ID (109)
                + "007c000109"),     // QFI (124): 9
                ie.value());
        PfcpQer upd = PfcpIes.parseUpdateQer(ie);
        assertEquals(1, upd.qerId());
        assertEquals(9, upd.qfi());
        assertNull(upd.mbr());
        assertNull(upd.gbr());
    }

    @Test
    void qfiReachesSessionStateAndUpdates() {
        PfcpQer create = new PfcpQer(1, 3, null, null, 5);
        PfcpSessionState st = PfcpSessionState.empty().apply(List.of(PfcpIes.createQer(create)));
        assertEquals(5, st.qers().get(1).qfi());

        // §7.5.4.5 NOTE 1: IEs that need no change are absent and keep their previous values.
        PfcpSessionState modified = st.apply(List.of(PfcpIes.updateQer(1, null, null, null, 9)));
        assertEquals(3, modified.qers().get(1).gateStatus(), "gate unchanged when absent");
        assertEquals(9, modified.qers().get(1).qfi());
    }

    @Test
    void qfiRejectsOutOfRange() {
        assertThrows(IllegalArgumentException.class, () -> new PfcpQer(1, 3, null, null, 64));
        assertThrows(IllegalArgumentException.class, () -> new PfcpQer(1, 3, null, null, -1));
        assertThrows(IllegalArgumentException.class, () -> PfcpIes.qfi(64));
    }
}
