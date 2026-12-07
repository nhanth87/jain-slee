/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.jss7;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.jss7.event.Ss7Event;
import com.microjainslee.ra.jss7.event.Ss7MapEvent;

import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A dialog's session ends when the stack releases the dialog. A dialog this node closed
 * itself (END sent through the MAP adapter, the normal end of a USSD dialog) used to
 * keep its session, activity and SBB entity until the idle sweep, 300 s later: 7.4 KB
 * per dialog, a 1 GiB heap full at ~460 dialogs/s (lab, 2026-12-07).
 */
public class Ss7SessionEndsWithDialogTest {

    private Ss7ResourceAdaptor ra;
    private final List<String> created = new ArrayList<>();
    private final List<String> ended = new ArrayList<>();
    private final List<String> fired = new ArrayList<>();
    private Set<Class<?>> receivable;
    private volatile double backlog;

    @Before
    public void setUp() throws Exception {
        ra = new Ss7ResourceAdaptor();
        ra.setBootstrapPort(new RaBootstrapPort() {
            @Override
            public ActivityHandle createActivityHandle(String id) {
                created.add(id);
                return () -> id;
            }

            @Override
            public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) {
                fired.add(event.getClass().getSimpleName() + "@" + handle.getId());
            }

            @Override
            public void endActivity(ActivityHandle handle) {
                ended.add(handle.getId());
            }

            @Override
            public boolean hasReceiver(Class<? extends SleeEvent> eventType) {
                return receivable == null || receivable.contains(eventType);
            }

            @Override
            public double eventBacklog() {
                return backlog;
            }
        });
        Field activeField = Ss7ResourceAdaptor.class.getDeclaredField("active");
        activeField.setAccessible(true);
        ((AtomicBoolean) activeField.get(ra)).set(true);
    }

    @Test
    public void theSessionEndsWhenTheStackReleasesTheDialog() {
        ra.publish("42", begin("42"));
        ra.publish("42", new Ss7MapEvent.Dialog("42", Ss7MapEvent.Kind.RELEASE, null));
        assertEquals("still open: the release notice is an event like any other", List.of(), ended);

        ra.dialogReleased("42");

        assertEquals(List.of("42"), ended);
    }

    @Test
    public void aReleaseReportedTwiceEndsTheSessionOnce() {
        ra.publish("42", begin("42"));

        ra.dialogReleased("42");      // MAP adapter, under the dialog's name
        ra.dialogReleased("42");      // TCAP listener, under its OTID — the same for an inbound dialog

        assertEquals(List.of("42"), ended);
    }

    /** END received: the session ends on the END; the release notice behind it must not reopen it. */
    @Test
    public void aReleaseNoticeForAnEndedDialogDoesNotOpenANewSession() {
        Ss7Address addr = Ss7Address.of("1234", 8);
        ra.publish("42", begin("42"));
        ra.publish("42", new Ss7Event.TcapEnd("42", addr, List.of(), 0));
        assertEquals(List.of("42"), ended);

        ra.publish("42", new Ss7MapEvent.Dialog("42", Ss7MapEvent.Kind.RELEASE, null));
        ra.dialogReleased("42");

        assertEquals("one activity for the dialog", List.of("42"), created);
        assertEquals(List.of("42"), ended);
    }

    @Test
    public void aReleaseOfAnUnknownDialogDoesNothing() {
        ra.dialogReleased("77");
        ra.dialogReleased("?");
        ra.dialogReleased(null);

        assertEquals(List.of(), created);
        assertEquals(List.of(), ended);
    }

    /** Event types no SBB receives are not fired; the dialog is tracked all the same. */
    @Test
    public void eventsNobodyReceivesAreNotFired() {
        receivable = Set.of(Ss7MapEvent.Dialog.class);

        ra.publish("42", begin("42"));
        ra.publish("42", new Ss7MapEvent.Dialog("42", Ss7MapEvent.Kind.DELIMITER, null));
        ra.dialogReleased("42");

        assertEquals(List.of("Dialog@42"), fired);
        assertEquals(List.of("42"), created);
        assertEquals(List.of("42"), ended);
    }

    /**
     * Overload control: a new dialog is refused while the event queue is half full or
     * more, and accepted again as soon as it is not — decided per dialog.
     */
    @Test
    public void aNewDialogIsRefusedWhileTheEventQueueIsHalfFull() {
        backlog = 0.49;
        assertTrue(ra.admitsNewDialog());

        backlog = 0.50;
        assertFalse(ra.admitsNewDialog());
        assertFalse(ra.admitsNewDialog());
        assertEquals(2, ra.refusedDialogs());

        backlog = 0.10;
        assertTrue("accepted again without waiting for anything", ra.admitsNewDialog());
        assertEquals(2, ra.refusedDialogs());
    }

    private static Ss7Event.TcapBegin begin(String dialogId) {
        Ss7Address addr = Ss7Address.of("1234", 8);
        return new Ss7Event.TcapBegin(dialogId, addr, addr, 1, List.of(), true, 0);
    }
}
