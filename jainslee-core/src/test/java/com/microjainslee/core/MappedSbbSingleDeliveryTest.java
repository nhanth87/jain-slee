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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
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
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;

/**
 * An RA fires the events of one activity from one thread and ends the activity when its
 * dialog is over; many activities run at the same time. Every event reaches the mapped
 * SBB exactly once — a second delivery makes a gateway call its application server twice
 * for one request.
 */
public class MappedSbbSingleDeliveryTest {

    record Step(String activity, int n) implements SleeEvent { }

    static final ConcurrentHashMap<Step, AtomicInteger> DELIVERIES = new ConcurrentHashMap<>();
    /** Events an SBB got from an activity other than the one it was created for. */
    static final AtomicInteger FOREIGN = new AtomicInteger();

    @SbbAnnotation(name = "DialogSbb", vendor = "test", version = "1.0")
    public static final class DialogSbb implements Sbb, SleeEventHandler {
        private String activity;

        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            String from = event instanceof Step step ? step.activity()
                    : event instanceof Unmapped unmapped ? unmapped.activity() : null;
            if (from != null) {
                if (activity == null) {
                    activity = from;
                } else if (!activity.equals(from)) {
                    FOREIGN.incrementAndGet();
                }
            }
            if (event instanceof Step step) {
                DELIVERIES.computeIfAbsent(step, k -> new AtomicInteger()).incrementAndGet();
            }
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
            return "single-delivery-ra";
        }

        @Override
        public void sendCommand(OutboundCommand command) {
        }
    }

    private MicroSleeContainer container;

    @After
    public void stop() {
        if (container != null) {
            container.stop();
        }
    }

    @Test(timeout = 120_000)
    public void everyEventOfEveryActivityIsDeliveredOnce() throws Exception {
        DELIVERIES.clear();
        container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .eventRouterBufferSize(16384)
                .preferVirtualThreads(true)
                .eventDeliveryMode(EventDeliveryMode.ASYNC_COMMIT)
                .build());
        container.start();
        container.createIesDispatcher();
        container.registerSbbType(DialogSbb.class, DialogSbb::new);
        container.mapEventToSbb(Step.class, "DialogSbb");
        TestRa ra = new TestRa();
        container.registerRa(ra, ra);
        RaBootstrapPort bootstrap = ra.bootstrap;

        int producers = 4;
        int perProducer = 5_000;
        int eventsPerActivity = 3;
        CountDownLatch done = new CountDownLatch(producers);
        List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            int producer = p;
            Thread t = new Thread(() -> {
                ActivityHandle previous = null;
                for (int i = 0; i < perProducer; i++) {
                    String id = Integer.toString(producer * perProducer + i + 1);
                    ActivityHandle handle = bootstrap.createActivityHandle(id);
                    for (int n = 0; n < eventsPerActivity; n++) {
                        bootstrap.fireEvent(new Step(id, n), handle, null);
                    }
                    if (previous != null) {
                        bootstrap.endActivity(previous);   // the dialog before this one is over
                    }
                    previous = handle;
                }
                done.countDown();
            }, "ingress-" + p);
            threads.add(t);
        }
        threads.forEach(Thread::start);
        assertTrue("every producer fired its events", done.await(90, TimeUnit.SECONDS));

        int expected = producers * perProducer * eventsPerActivity;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (total() < expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(200);                                  // a late second delivery would land here

        long twice = DELIVERIES.values().stream().filter(c -> c.get() > 1).count();
        assertEquals("events delivered more than once", 0, twice);
        assertEquals("every event delivered", expected, total());
    }

    /**
     * The first events of one activity fired from two threads at once (an RA that decodes
     * the payload on another thread than the one reporting the dialog). With an IES
     * dispatcher bound and no IES method on the SBB every lookup allocates a new entity, so
     * both threads used to attach one: each event of the activity was then handled twice.
     */
    @Test(timeout = 120_000)
    public void firstEventsFiredFromTwoThreadsAttachOneEntity() throws Exception {
        DELIVERIES.clear();
        container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .eventRouterBufferSize(16384)
                .preferVirtualThreads(true)
                .eventDeliveryMode(EventDeliveryMode.ASYNC_COMMIT)
                .build());
        container.start();
        container.createIesDispatcher();
        container.registerSbbType(DialogSbb.class, DialogSbb::new);
        container.mapEventToSbb(Step.class, "DialogSbb");
        TestRa ra = new TestRa();
        container.registerRa(ra, ra);
        RaBootstrapPort bootstrap = ra.bootstrap;

        int activities = 3_000;
        java.util.concurrent.ExecutorService pair = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < activities; i++) {
                String id = "pair-" + i;
                ActivityHandle handle = bootstrap.createActivityHandle(id);
                java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(2);
                java.util.concurrent.Future<?> a = pair.submit(() -> fireTogether(bootstrap, together, new Step(id, 0), handle));
                java.util.concurrent.Future<?> b = pair.submit(() -> fireTogether(bootstrap, together, new Step(id, 1), handle));
                a.get(10, TimeUnit.SECONDS);
                b.get(10, TimeUnit.SECONDS);
                bootstrap.fireEvent(new Step(id, 2), handle, null);
            }
        } finally {
            pair.shutdownNow();
        }

        int expected = activities * 3;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (total() < expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(200);

        long twice = DELIVERIES.values().stream().filter(c -> c.get() > 1).count();
        assertEquals("events delivered more than once", 0, twice);
        assertEquals("every event delivered", expected, total());
    }

    record Unmapped(String activity) implements SleeEvent { }

    /**
     * An event type nobody mapped is the first event of an activity (an RA reports the raw
     * TC-BEGIN before the MAP dialog). The initial-event fallback looks for a root SBB;
     * with an IES dispatcher bound it used to pick the entity of another activity, which
     * then received every event of this one: one dialog's request was handled by its own
     * SBB and by another dialog's.
     */
    @Test(timeout = 60_000)
    public void anotherActivitysEntityNeverBecomesTheRootOfThisOne() throws Exception {
        DELIVERIES.clear();
        FOREIGN.set(0);
        container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .eventDeliveryMode(EventDeliveryMode.ASYNC_COMMIT)
                .build());
        container.start();
        container.createIesDispatcher();
        container.registerSbbType(DialogSbb.class, DialogSbb::new);
        container.mapEventToSbb(Step.class, "DialogSbb");
        TestRa ra = new TestRa();
        container.registerRa(ra, ra);
        RaBootstrapPort bootstrap = ra.bootstrap;

        ActivityHandle first = bootstrap.createActivityHandle("dialog-a");
        Step a = new Step("dialog-a", 0);
        bootstrap.fireEvent(a, first, null);                 // dialog-a has its entity now

        ActivityHandle second = bootstrap.createActivityHandle("dialog-b");
        bootstrap.fireEvent(new Unmapped("dialog-b"), second, null);
        Step b = new Step("dialog-b", 0);
        bootstrap.fireEvent(b, second, null);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (total() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        Thread.sleep(200);

        assertEquals("dialog-a's event", 1, DELIVERIES.get(a).get());
        assertEquals("dialog-b's event", 1, DELIVERIES.get(b).get());
        assertEquals("events of dialog-b handled by dialog-a's entity", 0, FOREIGN.get());
    }

    private static void fireTogether(RaBootstrapPort bootstrap, java.util.concurrent.CyclicBarrier together,
            Step step, ActivityHandle handle) {
        try {
            together.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        bootstrap.fireEvent(step, handle, null);
    }

    private static int total() {
        int sum = 0;
        for (AtomicInteger c : DELIVERIES.values()) {
            sum += c.get();
        }
        return sum;
    }
}
