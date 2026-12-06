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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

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
 * An entity the container creates for one activity through {@link
 * MicroSleeContainer#mapEventToSbb} belongs to that activity. The initial-event fallback
 * ("first registered SBB whose mask accepts the event") scanned every live entity,
 * these included: an unmapped event on a fresh activity (a TC-BEGIN before its MAP
 * service event) was attached to — and delivered to — another dialog's entity, and the
 * scan cost grew with the number of live dialogs (lab, 2026-12-04: ~19% of a node's CPU
 * at 500 TPS in firstMaskAcceptingSbb / EventMask.matches).
 */
public class MappedEntityRootIsolationTest {

    record Start(String activity) implements SleeEvent { }

    record Unmapped(String activity) implements SleeEvent { }

    /** One per delivery: which entity got which activity's event. */
    record Delivery(int entity, String entityActivity, String eventActivity) { }

    static final List<Delivery> SEEN = new CopyOnWriteArrayList<>();

    @SbbAnnotation(name = "PerActivitySbb", vendor = "test", version = "1.0")
    public static final class PerActivitySbb implements Sbb, SleeEventHandler {
        private String mine;

        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            if (event instanceof Start start) {
                mine = start.activity();
            }
            String of = event instanceof Start s ? s.activity() : ((Unmapped) event).activity();
            SEEN.add(new Delivery(System.identityHashCode(this), mine, of));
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
    public void anUnmappedEventOnAFreshActivityIsNotDeliveredToAnotherActivitysEntity() throws Exception {
        SEEN.clear();
        container = new MicroSleeContainer(MicroSleeConfiguration.builder().build());
        container.start();
        container.registerSbbType(PerActivitySbb.class, PerActivitySbb::new);   // no mask: accepts all
        container.mapEventToSbb(Start.class, "PerActivitySbb");

        ActivityContextInterface a = container.createActivityContext("dialog-a-" + System.nanoTime());
        container.routeEvent(new Start("a"), a);
        await(1);

        ActivityContextInterface b = container.createActivityContext("dialog-b-" + System.nanoTime());
        container.routeEvent(new Unmapped("b"), b);     // B's first event, before B's Start
        container.routeEvent(new Start("b"), b);
        await(2);
        Thread.sleep(300);                               // a stray delivery would land by now

        List<Delivery> seen = List.copyOf(SEEN);
        Delivery startA = only(seen, "a", "a");
        Delivery startB = only(seen, "b", "b");
        assertNotEquals("one entity per activity", startA.entity(), startB.entity());
        for (Delivery d : seen) {
            if (d.eventActivity().equals("b")) {
                // B's events reach B's own entity only. (Unmapped(b), published before
                // Start(b) attached B's entity, can still reach that entity: attachment
                // happens at publish time, delivery on the worker — a separate issue.)
                assertEquals("B's event went to another activity's entity: " + seen,
                        startB.entity(), d.entity());
            }
        }
        assertEquals("A's entity got exactly its own event: " + seen, 1,
                seen.stream().filter(d -> d.entity() == startA.entity()).count());
    }

    private static Delivery only(List<Delivery> seen, String entityActivity, String eventActivity) {
        List<Delivery> match = seen.stream()
                .filter(d -> entityActivity.equals(d.entityActivity()) && eventActivity.equals(d.eventActivity()))
                .toList();
        assertTrue("expected one " + entityActivity + ":" + eventActivity + " in " + seen, match.size() == 1);
        return match.get(0);
    }

    private static void await(int deliveries) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (SEEN.size() < deliveries && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }
}
