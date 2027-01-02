/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.core;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;

public class ClusterIdentityTest {

    private static MicroSleeConfiguration nothingDefault() {
        return MicroSleeConfiguration.builder()
                .eventRouterBufferSize(64).fanInQueueCapacity(128).fanInDrainBatchSize(7)
                .preferVirtualThreads(false).sbbPoolMin(1).sbbPoolMax(9).sbbPerVirtualThread(false)
                .sbbTypePoolMinIdle(2).eventDeliveryMode(EventDeliveryMode.ASYNC_COMMIT)
                .txEnabled(true).clusterEnabled(true).clusterStack("udp")
                .clusterInitialHosts("a[1]").sharedProfiles(true).nodeId("built")
                .codegenEnabled(false).deployDir("/x").tracePinnedThreads(true)
                .offHeapEnabled(false).offHeapStorageDir("/y").sbbSupervisionEnabled(false)
                .sbbRestartMaxAttempts(8).sbbRestartBackoffBaseMs(11).sbbRestartBackoffMaxMs(12)
                .sbbRestartReplayCapacity(13).build();
    }

    /** A setting added later and forgotten in toBuilder() fails here. */
    @Test
    public void toBuilderKeepsEverySetting() throws Exception {
        MicroSleeConfiguration original = nothingDefault();
        MicroSleeConfiguration copy = original.toBuilder().build();
        MicroSleeConfiguration defaults = MicroSleeConfiguration.defaults();
        for (Field f : MicroSleeConfiguration.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) {
                f.setAccessible(true);
                assertNotEquals("give it a value here: " + f.getName(), f.get(defaults), f.get(original));
                assertEquals(f.getName(), f.get(original), f.get(copy));
            }
        }
    }

    @Test
    public void theNodeIsNamedBeforeTheStart() {
        MicroSleeContainer container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .nodeId("built").clusterInitialHosts("a[1]").build());
        container.setClusterIdentity("ss7-2", null);
        assertEquals("ss7-2", container.getConfiguration().getNodeId());
        assertEquals("a[1]", container.getConfiguration().getClusterInitialHosts());
        container.setClusterIdentity(null, "b[2]");
        assertEquals("ss7-2", container.getConfiguration().getNodeId());
        assertEquals("b[2]", container.getConfiguration().getClusterInitialHosts());
        container.start();
        try {
            assertThrows(IllegalStateException.class, () -> container.setClusterIdentity("other", null));
        } finally {
            container.stop();
        }
    }
}
