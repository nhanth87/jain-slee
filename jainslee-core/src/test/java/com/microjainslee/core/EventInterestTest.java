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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.RaEndpointPort;
import com.microjainslee.api.SleeEvent;

import org.junit.After;
import org.junit.Test;

/**
 * A resource adaptor can ask whether anybody can receive an event type, and skip firing
 * the ones nobody can: they crossed the router's ring only to be dropped by every event
 * mask (lab, 2026-12-07: 5.4 of the 7.4 events of a USSD dialog). It can also read how
 * full the event queue is, to refuse new work while the SLEE is behind.
 */
public class EventInterestTest {

    record Wanted() implements SleeEvent { }

    record Noise() implements SleeEvent { }

    /** Keeps the bootstrap port the container hands to an RA. */
    static final class CapturingRa implements RaEndpointPort {
        volatile RaBootstrapPort bootstrap;

        @Override
        public void activate(RaBootstrapPort port) {
            this.bootstrap = port;
        }

        @Override
        public void deactivate() {
        }

        @Override
        public String getRaName() {
            return "capturing-ra";
        }
    }

    private MicroSleeContainer container;

    @After
    public void stop() {
        if (container != null) {
            container.stop();
        }
    }

    @Test
    public void onlyEventTypesSomeMaskAcceptsHaveAReceiver() {
        EventInterest interest = new EventInterest();
        assertFalse("no mask seen yet", interest.accepts(Wanted.class));

        interest.add(new EventMask(Wanted.class));

        assertTrue(interest.accepts(Wanted.class));
        assertFalse(interest.accepts(Noise.class));
    }

    @Test
    public void anAcceptAllMaskMakesEveryEventTypeReceivable() {
        EventInterest interest = new EventInterest();
        interest.add(new EventMask(Wanted.class));
        assertFalse(interest.accepts(Noise.class));

        interest.add(EventMask.ACCEPT_ALL);

        assertTrue(interest.accepts(Noise.class));
    }

    @Test
    public void aMissingMaskIsTheAcceptAllDefault() {
        EventInterest interest = new EventInterest();
        interest.add(null);
        assertTrue(interest.accepts(Noise.class));
    }

    @Test
    public void anEmptyMaskReceivesNothing() {
        EventInterest interest = new EventInterest();
        interest.add(EventMask.EMPTY);
        assertFalse(interest.accepts(Wanted.class));
    }

    @Test
    public void anSbbObjectTheContainerCannotReadAMaskFromGetsEverything() {
        EventInterest interest = new EventInterest();
        interest.addUnknownReceiver();
        assertTrue(interest.accepts(Noise.class));
    }

    /** An entity's mask reaches the interest every time it is set, also when widened at run time. */
    @Test
    public void anEntityMaskIsReportedWheneverItIsSet() {
        EventInterest interest = new EventInterest();
        SbbEntityState state = new SbbEntityState();
        state.observeMask(interest::add);

        state.setEventMask(new EventMask(Wanted.class));
        assertTrue(interest.accepts(Wanted.class));
        assertFalse(interest.accepts(Noise.class));

        state.setEventMask(new EventMask(Wanted.class, Noise.class));
        assertTrue(interest.accepts(Noise.class));
    }

    /** The bootstrap port answers from the container; an SBB deployed without a mask receives everything. */
    @Test(timeout = 30_000)
    public void theBootstrapPortAnswersForTheContainer() throws InterruptedException {
        container = new MicroSleeContainer(MicroSleeConfiguration.builder().build());
        container.start();
        CapturingRa ra = new CapturingRa();
        container.registerRa(ra);
        container.registerSbb("accept-all-" + System.nanoTime(), new NoopSbb());

        assertTrue(container.hasReceiverFor(Noise.class));
        assertTrue(ra.bootstrap.hasReceiver(Noise.class));
        // The backlog counts work on the SBB threads too: let the entity's activation finish.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (ra.bootstrap.eventBacklog() != 0.0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals("an idle container has no backlog", 0.0, ra.bootstrap.eventBacklog(), 0.0);
    }

    public static final class NoopSbb implements com.microjainslee.api.Sbb {
    }
}
