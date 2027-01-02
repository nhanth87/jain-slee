/*
 * micro-jainslee 1.2.4
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.core;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.ProfileFacility;
import com.microjainslee.api.ProfileID;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.RaEndpointPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.core.SleeRoleCheck.Finding;
import com.microjainslee.core.SleeRoleCheck.Rule;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** An SBB is logic, an RA is network/database, a Profile is user data. */
public class SleeRoleCheckTest {

    private MicroSleeContainer container;

    @Before
    public void setUp() {
        clearProperties();
        container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .eventRouterBufferSize(64).preferVirtualThreads(false).sbbPerVirtualThread(false).build());
    }

    @After
    public void tearDown() {
        clearProperties();
        container.stop();
    }

    private static void clearProperties() {
        System.clearProperty(SleeRoleCheck.MODE_PROPERTY);
        System.clearProperty(SleeRoleCheck.ALLOW_PROPERTY);
    }

    // ── fixtures ─────────────────────────────────────────────────────

    /** As it should be: constants, entity state, user data through the SbbContext. */
    public static class CleanSbb implements Sbb, SleeEventHandler {
        private static final Map<String, String> ROUTES = Map.of("a", "b");
        private static final String TABLE = "Subscriber";
        private final Map<String, String> thisSession = new HashMap<>();
        private SbbContext ctx;

        @Override public void setSbbContext(SbbContext context) { this.ctx = context; }

        @Override public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            ProfileFacility profiles = ctx.getProfileFacility();
            thisSession.put(ROUTES.get("a"), TABLE);
            profiles.addToLong(new ProfileID(TABLE, "84901234567"), "requests", 1);
        }
    }

    public static class JdbcSbb implements Sbb {
        void query(javax.sql.DataSource ds) throws Exception {
            try (java.sql.Connection c = ds.getConnection()) {
                c.commit();
            }
        }
    }

    public static class HttpFieldSbb implements Sbb {
        java.net.http.HttpClient unusedClient;
    }

    public static class ThreadSbb implements Sbb {
        void work() {
            Thread.startVirtualThread(() -> { });
        }
    }

    public static class BlockingSbb implements Sbb {
        void work() throws Exception {
            Thread.sleep(1);
            new CompletableFuture<String>().get();
        }
    }

    public static class SharedStateSbb implements Sbb {
        static final Map<String, String> SESSIONS = new HashMap<>();
        static int counter;
        private final Map<String, String> plain = new HashMap<>();
        private final ConcurrentHashMap<String, String> registrations = new ConcurrentHashMap<>();
    }

    public static class InheritingSbb extends JdbcSbb { }

    public static class NestedSbb implements Sbb {
        static final class Helper {
            void nap() throws InterruptedException {
                Thread.sleep(5);
            }
        }
    }

    public static class GoodRa implements RaEndpointPort {
        @Override public void activate(RaBootstrapPort bootstrap) { }
        @Override public void deactivate() { }
        @Override public String getRaName() { return "good-ra"; }
    }

    public static final class ProfileWritingRa extends GoodRa {
        private ProfileFacility profiles;

        @Override public void activate(RaBootstrapPort bootstrap) {
            if (profiles != null) {
                profiles.removeProfile(new ProfileID("Subscriber", "x"));
            }
        }
    }

    private static Map<Rule, Long> rulesOf(Class<?> type) {
        return SleeRoleCheck.checkSbb(type).stream()
                .filter(f -> !f.className().equals(SleeRoleCheckTest.class.getName()))
                .collect(Collectors.groupingBy(Finding::rule, Collectors.counting()));
    }

    // ── rules ────────────────────────────────────────────────────────

    @Test
    public void logicOnlySbbIsClean() {
        assertEquals(List.of(), SleeRoleCheck.checkSbb(CleanSbb.class));
    }

    @Test
    public void networkAndDatabaseAreFound() {
        assertTrue(rulesOf(JdbcSbb.class).containsKey(Rule.NETWORK_OR_DB));
        assertTrue("a field alone is enough", rulesOf(HttpFieldSbb.class).containsKey(Rule.NETWORK_OR_DB));
        assertTrue("inherited", rulesOf(InheritingSbb.class).containsKey(Rule.NETWORK_OR_DB));
        assertFalse("a value type is no I/O", SleeRoleCheck.isNetworkOrDb("java/sql/Timestamp"));
    }

    @Test
    public void threadsAndWaitsAreFound() {
        assertEquals(Map.of(Rule.THREAD, 1L), rulesOf(ThreadSbb.class));
        assertEquals(Map.of(Rule.BLOCKING, 2L), rulesOf(BlockingSbb.class));
    }

    @Test
    public void sharedStateIsFoundAndEntityStateIsNot() {
        List<String> details = SleeRoleCheck.checkSbb(SharedStateSbb.class).stream()
                .map(Finding::detail).sorted().toList();
        assertEquals(List.of("concurrent map registrations", "static SESSIONS", "static counter"), details);
    }

    @Test
    public void raThatTouchesProfilesIsFound() {
        assertEquals(List.of(), SleeRoleCheck.checkRa(GoodRa.class));
        assertEquals(List.of(Rule.RA_LOGIC),
                SleeRoleCheck.checkRa(ProfileWritingRa.class).stream().map(Finding::rule).distinct().toList());
    }

    // ── container ────────────────────────────────────────────────────

    @Test
    public void strictModeRefusesEveryTime() {
        System.setProperty(SleeRoleCheck.MODE_PROPERTY, "strict");
        container.registerSbbType(CleanSbb.class, CleanSbb::new);
        for (int i = 0; i < 2; i++) {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> container.registerSbbType(JdbcSbb.class, JdbcSbb::new));
            assertTrue(refused.getMessage(), refused.getMessage().contains("java.sql.Connection"));
        }
        assertThrows(IllegalStateException.class, () -> container.registerRa(new ProfileWritingRa()));
        container.registerRa(new GoodRa());
        container.start();
        assertThrows(IllegalStateException.class, () -> container.registerSbb("t", new ThreadSbb()));
    }

    @Test
    public void warnIsTheDefaultAndClassesCanBeExempt() {
        container.registerSbbType(JdbcSbb.class, JdbcSbb::new);

        System.setProperty(SleeRoleCheck.MODE_PROPERTY, "strict");
        System.setProperty(SleeRoleCheck.ALLOW_PROPERTY, "com.example.Other, " + SleeRoleCheckTest.class.getName());
        container.registerSbbType(BlockingSbb.class, BlockingSbb::new);

        System.setProperty(SleeRoleCheck.MODE_PROPERTY, "off");
        System.clearProperty(SleeRoleCheck.ALLOW_PROPERTY);
        container.registerSbbType(ThreadSbb.class, ThreadSbb::new);
    }
}
