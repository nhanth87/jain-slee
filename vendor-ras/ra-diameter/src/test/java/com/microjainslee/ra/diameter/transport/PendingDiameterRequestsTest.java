/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.diameter.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** RFC 6733 §6.2.1, text lines 4497-4501: answers match pending requests by Hop-by-Hop on that peer. */
public class PendingDiameterRequestsTest {

    @Test
    public void answerNeedsSamePeerHopByHopAndSessionAndCanOnlyCompleteOnce() {
        PendingDiameterRequests pending = new PendingDiameterRequests(0);
        assertTrue(pending.remember("peer-a", 0x1234L, 16_777_216L, 300, "cx;1", 10L));

        assertEquals(PendingDiameterRequests.Match.UNKNOWN,
                pending.match("peer-b", 0x1234L, 16_777_216L, 300, "cx;1", 11L));
        assertEquals(PendingDiameterRequests.Match.MISMATCHED,
                pending.match("peer-a", 0x1234L, 16_777_216L, 300, "unknown-session", 12L));
        assertEquals(PendingDiameterRequests.Match.MATCHED,
                pending.match("peer-a", 0x1234L, 16_777_216L, 300, "cx;1", 13L));
        assertEquals(PendingDiameterRequests.Match.UNKNOWN,
                pending.match("peer-a", 0x1234L, 16_777_216L, 300, "cx;1", 14L));
    }

    @Test
    public void lateAndMissingHopByHopAnswersAreDiscarded() {
        PendingDiameterRequests pending = new PendingDiameterRequests(1);
        assertTrue(pending.remember("peer-a", 7L, 16_777_216L, 300, "cx;2", 100L));

        assertEquals(PendingDiameterRequests.Match.EXPIRED,
                pending.match("peer-a", 7L, 16_777_216L, 300, "cx;2", 1_000_101L));
        assertEquals(PendingDiameterRequests.Match.UNKNOWN,
                pending.match("peer-a", 7L, 16_777_216L, 300, "cx;2", 1_000_102L));
        assertEquals(PendingDiameterRequests.Match.UNKNOWN,
                pending.match("peer-a", null, 16_777_216L, 300, "cx;2", 1_000_103L));
        assertTrue(pending.remember("peer-a", 8L, 16_777_216L, 300, "cx;3", 100L));
        assertFalse(pending.remember("peer-a", 8L, 16_777_216L, 300, "cx;4", 101L));
    }
}
