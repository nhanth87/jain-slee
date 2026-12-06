/*
 * micro-jainslee 1.2.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.core;

import static org.junit.Assert.assertEquals;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.SbbAnnotation;

import org.junit.After;
import org.junit.Test;

/**
 * An SBB delivered inline on the router's single worker fires events (an RA refusing a
 * command reports it back synchronously; a gateway fans out). With the ring full, the
 * worker blocked in {@code RingBuffer.next()} waiting for a slot only it could free:
 * every producer spun behind it forever (lab, 2026-12-01: an ss7 node at 275% CPU for
 * hours, its shutdown hook never finishing).
 */
public class EventRouterWorkerSelfPublishTest {

    record Kick() implements SleeEvent { }

    record Tick(int n) implements SleeEvent { }

    static final AtomicInteger TICKS = new AtomicInteger();
    static volatile MicroSleeContainer container;

    @SbbAnnotation(name = "FanOutSbb", vendor = "test", version = "1.0")
    public static final class FanOutSbb implements Sbb, SleeEventHandler {
        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            if (event instanceof Kick) {
                for (int i = 0; i < 50; i++) {
                    container.routeEvent(new Tick(i), aci);      // 50 events into an 8-slot ring
                }
            } else if (event instanceof Tick) {
                TICKS.incrementAndGet();
            }
        }
    }

    @After
    public void stop() {
        if (container != null) {
            container.stop();
            container = null;
        }
    }

    /** SBB on its entity thread (the default): the existing overflow path. */
    @Test(timeout = 30_000)
    public void anSbbOnItsEntityThreadFillingTheRingIsDelivered() throws Exception {
        assertAllTicksDelivered(MicroSleeConfiguration.builder().eventRouterBufferSize(8).build());
    }

    /**
     * SBB run inline on the router's worker: INLINE delivery, no entity pool, or the SYNC
     * MISSING_ENTITY fallback (the lab's path). The worker must not block on its own ring.
     */
    @Test(timeout = 30_000)
    public void anSbbInlineOnTheWorkerFillingTheRingDoesNotDeadlockTheRouter() throws Exception {
        assertAllTicksDelivered(MicroSleeConfiguration.builder().eventRouterBufferSize(8)
                .eventDeliveryMode(EventDeliveryMode.INLINE).build());
    }

    private void assertAllTicksDelivered(MicroSleeConfiguration cfg) throws Exception {
        TICKS.set(0);
        container = new MicroSleeContainer(cfg);
        container.start();
        container.registerSbbType(FanOutSbb.class, FanOutSbb::new);
        container.mapEventToSbb(Kick.class, "FanOutSbb");
        container.mapEventToSbb(Tick.class, "FanOutSbb");

        container.routeEvent(new Kick(), container.createActivityContext("fan-out-" + System.nanoTime()));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (TICKS.get() < 50 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals("every event the SBB fired was delivered", 50, TICKS.get());
    }
}
