/*
 * micro-jainslee 1.1.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */


package com.microjainslee.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.List;

import org.jgroups.JChannel;
import org.jgroups.protocols.FD_ALL3;
import org.jgroups.protocols.MERGE3;
import org.jgroups.protocols.VERIFY_SUSPECT2;
import org.junit.jupiter.api.Test;

class ClusterTimingTest {

    /** JGroups itself parses every stack, so an unknown attribute fails here. */
    @Test
    void everyStackRunsOnTheConfiguredTiming() throws Exception {
        ClusterTiming t = new ClusterTiming(2_000, 400, 700, 900, 2_500, 5_000);
        for (List<String> s : List.of(List.of("tcp", "127.0.0.1[7800]"), List.of("tcp", ""), List.of("udp", ""))) {
            String xml = ClusterManager.stackXml(s.get(0), s.get(1), t);
            try (JChannel ch = new JChannel(new java.io.ByteArrayInputStream(xml.getBytes()))) {
                FD_ALL3 fd = ch.getProtocolStack().findProtocol(FD_ALL3.class);
                assertThat(fd.getTimeout()).isEqualTo(2_000);
                assertThat(fd.getInterval()).isEqualTo(400);
                VERIFY_SUSPECT2 verify = ch.getProtocolStack().findProtocol(VERIFY_SUSPECT2.class);
                assertThat(verify.getTimeout()).isEqualTo(700);
                MERGE3 merge = ch.getProtocolStack().findProtocol(MERGE3.class);
                assertThat(merge.getMaxInterval()).isEqualTo(2_500);
            }
        }
    }

    @Test
    void valuesThatCauseFalseSuspicionsOrFailingWritesAreRefused() {
        assertThatIllegalArgumentException().isThrownBy(() -> new ClusterTiming(1_000, 500, 500, 1_000, 3_000, 9_000));
        assertThatIllegalArgumentException().isThrownBy(() -> new ClusterTiming(3_000, 500, 1_000, 1_000, 3_000, 4_500));
        assertThatIllegalArgumentException().isThrownBy(() -> new ClusterTiming(3_000, 500, 1_000, 3_000, 3_000, 9_000));
    }

    @Test
    void theStallLimitIsShorterThanAnyExclusion() {
        ClusterTiming t = ClusterTiming.DEFAULT;
        assertThat(t.fdTimeoutMs() / 2).isLessThan(t.fdTimeoutMs() - t.fdIntervalMs());
    }
}
