/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */


package com.microjainslee.core;

import com.microjainslee.api.DurableProfileStore;
import com.microjainslee.api.ProfileAbstractCmp;
import com.microjainslee.api.ProfileID;
import com.microjainslee.api.ProfileMutation;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Every kind of change reaches the durable store, and comes back from it. */
public class ProfileDurabilityTest {

    private static final ProfileID ALICE = new ProfileID("Users", "alice");
    private static final ProfileID BOB = new ProfileID("Users", "bob");

    public static class UserProfile extends ProfileAbstractCmp {
    }

    private final Disk disk = new Disk();
    private InMemoryProfileFacility facility;

    @Before
    public void setUp() {
        facility = start();
    }

    @After
    public void tearDown() {
        facility.shutdown();
    }

    private InMemoryProfileFacility start() {
        InMemoryProfileFacility f = new InMemoryProfileFacility();
        f.createProfileTable("Users", UserProfile.class);
        f.setDurableStore(disk);
        f.rehydrateFromDurableStore();
        return f;
    }

    private void restart() {
        facility.flushSync(1, TimeUnit.SECONDS);
        facility.shutdown();
        facility = start();
    }

    @Test
    public void atomicChangesSurviveARestart() {
        facility.createProfile("Users", "alice", UserProfile.class);
        facility.flushSync(1, TimeUnit.SECONDS);

        facility.addToLong(ALICE, "balance", 100);
        facility.flushSync(1, TimeUnit.SECONDS);
        assertEquals(100L, disk.rows.get(ALICE).get("balance"));
        facility.compareAndSetField(ALICE, "status", null, "ACTIVE");
        facility.flushSync(1, TimeUnit.SECONDS);
        assertEquals("ACTIVE", disk.rows.get(ALICE).get("status"));
        facility.updateField(ALICE, "plan", old -> "GOLD");
        restart();

        assertEquals(100L, facility.readField(ALICE, "balance"));
        assertEquals("GOLD", facility.readField(ALICE, "plan"));
        assertTrue("an instance of the declared class",
                facility.getProfile(ALICE).getProfile() instanceof UserProfile);
    }

    @Test
    public void removedRowsStayRemoved() {
        facility.createProfile("Users", "alice", UserProfile.class);
        facility.createProfile("Users", "bob", UserProfile.class);
        restart();
        assertTrue(facility.profileExists(BOB));

        facility.removeProfile(BOB);
        restart();
        assertTrue(facility.profileExists(ALICE));
        assertFalse(facility.profileExists(BOB));

        facility.removeProfileTable("Users");
        restart();
        assertFalse(facility.profileExists(ALICE));
    }

    @Test
    public void anIndexCoversEarlierRowsAndCounters() {
        facility.createProfile("Users", "alice", UserProfile.class);
        facility.writeField(ALICE, "plan", "GOLD");
        facility.addToLong(ALICE, "level", 1);
        facility.registerIndex("Users", "plan");
        facility.registerIndex("Users", "level");
        assertEquals(1, facility.findProfilesByAttribute("Users", "plan", "GOLD").size());
        facility.addToLong(ALICE, "level", 1);
        assertEquals(0, facility.findProfilesByAttribute("Users", "level", 1L).size());
        assertEquals(1, facility.findProfilesByAttribute("Users", "level", 2L).size());
    }

    @Test
    public void aRowOfUnknownClassIsReadAndWrittenByName() {
        facility.createProfile("Users", "alice", UserProfile.class);
        facility.writeField(ALICE, "plan", "GOLD");
        facility.flushSync(1, TimeUnit.SECONDS);
        facility.shutdown();
        facility = new InMemoryProfileFacility();
        facility.createProfileTable("Users");
        facility.setDurableStore(disk);
        facility.rehydrateFromDurableStore();

        var row = facility.getProfile(ALICE).getProfile();
        assertEquals("GOLD", row.getCmpField("plan"));
        row.setCmpField("plan", "FREE");
        assertEquals("FREE", facility.readField(ALICE, "plan"));
        assertEquals(List.of("plan"), List.of(row.getCmpFieldNames()));
    }

    private static final class Disk implements DurableProfileStore {
        final Map<ProfileID, Map<String, Object>> rows = new HashMap<>();

        @Override
        public synchronized void storeBatch(List<ProfileMutation> mutations) {
            for (ProfileMutation m : mutations) {
                if (m.getType() == ProfileMutation.Type.DELETE) {
                    rows.remove(m.getId());
                } else {
                    rows.put(m.getId(), new HashMap<>(m.getFields()));
                }
            }
        }

        @Override
        public synchronized Map<String, Map<String, Object>> loadTable(String tableName) {
            Map<String, Map<String, Object>> out = new HashMap<>();
            rows.forEach((id, fields) -> out.put(id.getProfileName(), fields));
            return out;
        }

        @Override
        public synchronized Map<String, Object> loadFields(ProfileID id) {
            return rows.get(id);
        }

        @Override
        public synchronized void storeFields(ProfileID id, Map<String, Object> fields) {
            rows.put(id, new HashMap<>(fields));
        }

        @Override
        public synchronized void remove(ProfileID id) {
            rows.remove(id);
        }
    }
}
