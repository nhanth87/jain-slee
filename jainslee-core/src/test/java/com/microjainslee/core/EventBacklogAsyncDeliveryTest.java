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
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Test;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.RaEndpointPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.SbbAnnotation;

/**
 * {@link RaBootstrapPort#eventBacklog()} with ASYNC_COMMIT delivery. The router hands an event
 * to the SBB's thread and is done with it, so its ring stays empty however far the SBBs fall
 * behind: a gateway offered twice its capacity reported a backlog of 0% and its overload
 * control refused nothing while the heap filled up.
 */
public class EventBacklogAsyncDeliveryTest {

    record Work(String activity, int n) implements SleeEvent { }

    static volatile CountDownLatch gate = new CountDownLatch(1);
    static final AtomicInteger HANDLED = new AtomicInteger();

    @SbbAnnotation(name = "SlowDialogSbb", vendor = "test", version = "1.0")
    public static final class SlowDialogSbb implements Sbb, SleeEventHandler {
        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            try {
                gate.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            HANDLED.incrementAndGet();
        }
    }

    private static final class TestRa implements RaEndpointPort, RaCommandPort {
        volatile RaBootstrapPort bootstrap;

        @Override
        public void activate(RaBootstrapPort port) {
            this.bootstrap = port;
        }

        @Override
        public void deactivate() {
            this.bootstrap = null;
        }

        @Override
        public String getRaName() {
            return "backlog-ra";
        }

        @Override
        public void sendCommand(OutboundCommand command) {
        }
    }

    private MicroSleeContainer container;

    @After
    public void stop() {
        gate.countDown();
        if (container != null) {
            container.stop();
        }
    }

    private RaBootstrapPort start() {
        gate = new CountDownLatch(1);
        HANDLED.set(0);
        container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .eventRouterBufferSize(64)
                .preferVirtualThreads(true)
                .eventDeliveryMode(EventDeliveryMode.ASYNC_COMMIT)
                .build());
        container.start();
        container.registerSbbType(SlowDialogSbb.class, SlowDialogSbb::new);
        container.mapEventToSbb(Work.class, "SlowDialogSbb");
        TestRa ra = new TestRa();
        container.registerRa(ra, ra);
        return ra.bootstrap;
    }

    private static void await(String what, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(what, condition.getAsBoolean());
    }

    @Test(timeout = 60_000)
    public void deliveriesWaitingOnSbbThreadsCountAsBacklog() throws Exception {
        RaBootstrapPort bootstrap = start();
        assertEquals("idle", 0.0, bootstrap.eventBacklog(), 0.0);

        int dialogs = 40;                                    // 40 of 64: above the half that sheds load
        for (int i = 0; i < dialogs; i++) {
            String id = "dialog-" + i;
            bootstrap.fireEvent(new Work(id, 0), bootstrap.createActivityHandle(id), null);
        }

        await("the SBBs' unfinished work shows as backlog", () -> bootstrap.eventBacklog() >= 0.5);

        gate.countDown();
        await("every event handled", () -> HANDLED.get() == dialogs);
        await("no backlog once the SBBs caught up", () -> bootstrap.eventBacklog() == 0.0);
    }

    @Test(timeout = 60_000)
    public void deliveriesDroppedWithTheirEntityLeaveNoBacklogBehind() throws Exception {
        RaBootstrapPort bootstrap = start();
        ActivityHandle handle = bootstrap.createActivityHandle("dialog-x");
        for (int n = 0; n < 6; n++) {                         // one running, five queued behind it
            bootstrap.fireEvent(new Work("dialog-x", n), handle, null);
        }
        await("one running and five queued", () -> bootstrap.eventBacklog() >= 6.0 / 64);

        // The entity goes away with deliveries still queued for it. Whether its slot drops them
        // or still runs them, none may stay counted. (The removal waits for the SBB's thread,
        // so it runs beside the test while the first delivery is let through.)
        Thread remover = new Thread(() -> container.releaseEntity("SlowDialogSbb/dialog-x"), "remover");
        remover.start();
        Thread.sleep(200);
        gate.countDown();
        remover.join(TimeUnit.SECONDS.toMillis(20));

        await("dropped deliveries are not counted for ever", () -> bootstrap.eventBacklog() == 0.0);
    }
}
