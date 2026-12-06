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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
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
 * Threads that ask for the same entity id at the same time get one entity. Each used to
 * find no entity and create its own; with {@link MicroSleeContainer#mapEventToSbb} every
 * one was attached to the activity and each later event was delivered to all of them.
 */
public class ConcurrentEntityAcquireTest {

    static final AtomicInteger CREATED = new AtomicInteger();

    @SbbAnnotation(name = "CountedSbb", vendor = "test", version = "1.0")
    public static final class CountedSbb implements Sbb, SleeEventHandler {
        public CountedSbb() {
            CREATED.incrementAndGet();
        }

        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        }
    }

    private MicroSleeContainer container;

    @After
    public void stop() {
        if (container != null) {
            container.stop();
        }
    }

    @Test(timeout = 30_000)
    public void concurrentAcquiresOfOneIdShareOneEntity() throws Exception {
        container = new MicroSleeContainer(MicroSleeConfiguration.builder().build());
        container.start();
        container.registerSbbType(CountedSbb.class, CountedSbb::new);

        for (int round = 0; round < 20; round++) {
            String id = "entity-" + round;
            int threads = 16;
            CountDownLatch go = new CountDownLatch(1);
            List<SimpleSbbLocalObject> got = new ArrayList<>();
            List<Thread> all = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                Thread th = new Thread(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    SimpleSbbLocalObject o = container.acquireEntity(id, CountedSbb.class);
                    synchronized (got) {
                        got.add(o);
                    }
                });
                all.add(th);
                th.start();
            }
            go.countDown();
            for (Thread th : all) {
                th.join(TimeUnit.SECONDS.toMillis(10));
            }
            assertEquals(threads, got.size());
            Map<SimpleSbbLocalObject, Boolean> distinct = new IdentityHashMap<>();
            got.forEach(o -> distinct.put(o, Boolean.TRUE));
            assertEquals("round " + round + ": entities for one id", 1, distinct.size());
            assertTrue(container.getSbbLocalObject(id) == got.get(0));
        }
    }
}
