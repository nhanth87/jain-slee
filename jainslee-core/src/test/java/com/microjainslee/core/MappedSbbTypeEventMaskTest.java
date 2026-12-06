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

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.SbbAnnotation;

import org.junit.After;
import org.junit.Test;

/**
 * JSLEE §8.6: an SBB type registered with a default event mask receives only those
 * event types, also when the container creates its entity from
 * {@link MicroSleeContainer#mapEventToSbb}. That path acquired the entity with an
 * explicit ACCEPT_ALL, so the type's mask was never used (lab, 2026-12-01: a USSD SBB
 * masked to MAP service events still got every TC-BEGIN/CONTINUE and MAP dialog event,
 * ~4.5 deliveries per dialog instead of 2).
 */
public class MappedSbbTypeEventMaskTest {

    record Start() implements SleeEvent { }

    record Noise() implements SleeEvent { }

    record Wanted() implements SleeEvent { }

    static final List<String> SEEN = new CopyOnWriteArrayList<>();

    @SbbAnnotation(name = "MaskedSbb", vendor = "test", version = "1.0")
    public static final class MaskedSbb implements Sbb, SleeEventHandler {
        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            SEEN.add(event.getClass().getSimpleName());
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
    public void aMappedEntityGetsOnlyTheEventsItsTypeMaskAccepts() throws Exception {
        assertEquals(List.of("Start", "Wanted"),
                deliveredFor(new EventMask(Start.class, Wanted.class)));
    }

    @Test(timeout = 30_000)
    public void aTypeWithoutAMaskStillGetsEveryEvent() throws Exception {
        assertEquals(List.of("Start", "Noise", "Wanted"), deliveredFor(null));
    }

    private List<String> deliveredFor(EventMask typeMask) throws Exception {
        SEEN.clear();
        container = new MicroSleeContainer(MicroSleeConfiguration.builder().build());
        container.start();
        SbbTypePoolConfig.Builder config = SbbTypePoolConfig.builder(MaskedSbb::new);
        if (typeMask != null) {
            config.defaultEventMask(typeMask);
        }
        container.registerSbbType(MaskedSbb.class, config.build());
        container.mapEventToSbb(Start.class, "MaskedSbb");

        ActivityContextInterface aci = container.createActivityContext("mask-" + System.nanoTime());
        container.routeEvent(new Start(), aci);       // creates the entity through the mapping
        container.routeEvent(new Noise(), aci);
        container.routeEvent(new Wanted(), aci);

        int expected = typeMask == null ? 3 : 2;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (SEEN.size() < expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(200);                            // a stray delivery would land by now
        return List.copyOf(SEEN);
    }
}
