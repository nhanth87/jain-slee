/*
 * micro-jainslee example :: CMR
 */
package com.example.cmr.profile;

import com.microjainslee.api.ProfileAbstractCmp;
import com.microjainslee.api.ProfileAccessorInvoker;
import com.microjainslee.api.ProfileAlreadyExistsException;
import com.microjainslee.api.ProfileFacility;
import com.microjainslee.api.ProfileID;
import com.microjainslee.api.ProfileLocalObject;

import java.util.HashMap;
import java.util.Map;

/**
 * What the CMR remembers about its users and about the site. The SBBs hold logic only: these
 * rows outlive their entities, and with shared profiles every node shows the same numbers.
 */
public final class CmrProfiles {

    static final String USERS = "cmrUsers";
    static final String STATS = "cmrStats";
    private static final ProfileID SITE = new ProfileID(STATS, "site");

    private CmrProfiles() {
    }

    /** One row per admin user: session id → expiry in epoch milliseconds. */
    public static final class UserProfile extends ProfileAbstractCmp {

        @SuppressWarnings("unchecked")
        public Map<String, Long> getSessions() {
            try {
                return (Map<String, Long>) ProfileAccessorInvoker.getValue(this,
                        UserProfile.class.getDeclaredMethod("getSessions"));
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** One row with the counters of the site. */
    public static final class StatsProfile extends ProfileAbstractCmp {

        public long getPublished() {
            try {
                return (Long) ProfileAccessorInvoker.getValue(this,
                        StatsProfile.class.getDeclaredMethod("getPublished"));
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Call once per node before the first event. */
    public static void createTables(ProfileFacility profiles) {
        profiles.createProfileTable(USERS, UserProfile.class);
        profiles.createProfileTable(STATS, StatsProfile.class);
        createRow(profiles, SITE, StatsProfile.class);
    }

    public static void sessionOpened(ProfileFacility profiles, String user, String sessionId, long ttlSeconds) {
        ProfileID id = new ProfileID(USERS, user);
        createRow(profiles, id, UserProfile.class);
        long now = System.currentTimeMillis();
        profiles.updateField(id, "sessions", old -> {
            Map<String, Long> sessions = live(old, now);
            sessions.put(sessionId, now + ttlSeconds * 1000L);
            return sessions;
        });
    }

    public static void sessionClosed(ProfileFacility profiles, String user, String sessionId) {
        ProfileID id = new ProfileID(USERS, user);
        if (profiles.profileExists(id)) {
            long now = System.currentTimeMillis();
            profiles.updateField(id, "sessions", old -> {
                Map<String, Long> sessions = live(old, now);
                sessions.remove(sessionId);
                return sessions;
            });
        }
    }

    /** Sessions of all users that have not expired. */
    public static int activeSessions(ProfileFacility profiles) {
        long now = System.currentTimeMillis();
        return profiles.getProfileTable(USERS).getProfiles().stream()
                .mapToInt(row -> live(((UserProfile) row.getProfile()).getSessions(), now).size()).sum();
    }

    public static long articlePublished(ProfileFacility profiles) {
        return profiles.addToLong(SITE, "published", 1);
    }

    public static long publishedCount(ProfileFacility profiles) {
        ProfileLocalObject row = profiles.getProfile(SITE);
        return row == null ? 0 : ((StatsProfile) row.getProfile()).getPublished();
    }

    private static void createRow(ProfileFacility profiles, ProfileID id, Class<? extends ProfileAbstractCmp> type) {
        if (!profiles.profileExists(id)) {
            try {
                profiles.createProfile(id.getProfileTableName(), id.getProfileName(), type);
            } catch (ProfileAlreadyExistsException e) {
                // Created at the same moment by another thread or node.
            }
        }
    }

    private static Map<String, Long> live(Object stored, long now) {
        Map<String, Long> sessions = new HashMap<>();
        if (stored instanceof Map<?, ?> map) {
            map.forEach((session, expiry) -> {
                if ((Long) expiry > now) {
                    sessions.put((String) session, (Long) expiry);
                }
            });
        }
        return sessions;
    }
}
