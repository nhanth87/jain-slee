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

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.SbbAnnotation;

import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

/**
 * Producers (RA ingress threads) that find the router's ring full must wait without
 * burning CPU. {@code RingBuffer.next()} spins on {@code parkNanos(1)}: with ~40 TCAP
 * and MAP threads blocked on a full ring, the spinning took the CPU the router worker
 * and the SBB threads needed to drain it, and the node collapsed (lab, 2026-12-01: 4
 * cores at 100%, 60–87 runnable threads, ring full at 200 TPS, Tcap/Map callback
 * threads the top CPU users while doing no work).
 */
public class EventRouterFullRingProducerTest {

    record Work(int n) implements SleeEvent { }

    static final AtomicInteger HANDLED = new AtomicInteger();

    @SbbAnnotation(name = "SlowSbb", vendor = "test", version = "1.0")
    public static final class SlowSbb implements Sbb, SleeEventHandler {
        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            try {
                Thread.sleep(25);                               // a slow SBB: the ring fills up
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            HANDLED.incrementAndGet();
        }
    }

    private MicroSleeContainer container;

    @After
    public void stop() {
        if (container != null) {
            container.stop();
        }
    }

    @Test(timeout = 60_000)
    public void producersBlockedOnAFullRingDoNotSpin() throws Exception {
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        Assume.assumeTrue(mx.isThreadCpuTimeSupported());
        mx.setThreadCpuTimeEnabled(true);

        HANDLED.set(0);
        container = new MicroSleeContainer(MicroSleeConfiguration.builder().eventRouterBufferSize(8).build());
        container.start();
        container.registerSbbType(SlowSbb.class, SlowSbb::new);
        container.mapEventToSbb(Work.class, "SlowSbb");
        ActivityContextInterface aci = container.createActivityContext("full-ring-" + System.nanoTime());

        int producers = 16;
        int perProducer = 4;
        CountDownLatch done = new CountDownLatch(producers);
        long[] cpuNanos = new long[producers];
        List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            int id = p;
            Thread t = new Thread(() -> {
                for (int i = 0; i < perProducer; i++) {
                    container.routeEvent(new Work(id * 100 + i), aci);
                }
                cpuNanos[id] = mx.getCurrentThreadCpuTime();
                done.countDown();
            }, "ingress-" + p);
            threads.add(t);
        }
        long start = System.nanoTime();
        threads.forEach(Thread::start);
        assertTrue("every producer published", done.await(50, TimeUnit.SECONDS));
        long wallNanos = System.nanoTime() - start;

        long totalCpu = 0;
        for (long c : cpuNanos) {
            totalCpu += c;
        }
        // 64 events x 25 ms ≈ 1.6 s with most producers waiting the whole time. Waiting
        // threads cost next to nothing; spinning ones cost a few percent of a core each.
        double cpuPerWallPerProducer = (double) totalCpu / wallNanos / producers;
        assertTrue(String.format("producers burned %.1f%% of a core each while the ring was full",
                cpuPerWallPerProducer * 100), cpuPerWallPerProducer < 0.01);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (HANDLED.get() < producers * perProducer && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals("nothing lost", producers * perProducer, HANDLED.get());
    }
}
