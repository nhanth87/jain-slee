/*
 * micro-jainslee 1.2.4 — example application (example-quarkus-sip)
 */

package com.example.sipgateway.profile;

import com.microjainslee.api.ProfileAbstractCmp;
import com.microjainslee.api.ProfileAccessorInvoker;
import com.microjainslee.api.ProfileAlreadyExistsException;
import com.microjainslee.api.ProfileFacility;
import com.microjainslee.api.ProfileID;
import com.microjainslee.api.ProfileLocalObject;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where a SIP user can be reached: one row per address of record, holding its contacts and
 * when each of them expires. It is user data, so it lives in a Profile and not in the SBB:
 * it outlives the SBB entity, and with shared profiles an INVITE that arrives at another
 * node finds the contact too.
 */
public final class RegistrationProfile extends ProfileAbstractCmp {

    public static final String TABLE_NAME = "SipRegistration";
    public static final String CONTACTS = "contacts";

    private static final Method GET_CONTACTS = contactsGetter();

    /** Contact URI → expiry in epoch milliseconds; {@code null} when there never was one. */
    @SuppressWarnings("unchecked")
    public Map<String, Long> getContacts() {
        return (Map<String, Long>) ProfileAccessorInvoker.getValue(this, GET_CONTACTS);
    }

    /** Add, refresh or (with {@code expiresSeconds == 0}) remove a contact; drops expired ones. */
    public static void register(ProfileFacility profiles, String aor, String contact, int expiresSeconds) {
        ProfileID id = new ProfileID(TABLE_NAME, aor);
        if (!profiles.profileExists(id)) {
            if (expiresSeconds == 0) {
                return;
            }
            try {
                profiles.createProfile(TABLE_NAME, aor, RegistrationProfile.class);
            } catch (ProfileAlreadyExistsException e) {
                // A REGISTER of another device of this user was faster.
            }
        }
        long now = System.currentTimeMillis();
        // Atomic: two devices of one user may register at the same moment, on different nodes.
        profiles.updateField(id, CONTACTS, old -> {
            Map<String, Long> contacts = live(old, now);
            if (expiresSeconds == 0) {
                contacts.remove(contact);
            } else {
                contacts.put(contact, now + expiresSeconds * 1000L);
            }
            return contacts;
        });
    }

    /** Contacts of the user that have not expired. */
    public static List<String> lookup(ProfileFacility profiles, String aor) {
        ProfileLocalObject row = profiles.getProfile(new ProfileID(TABLE_NAME, aor));
        return row != null && row.getProfile() instanceof RegistrationProfile registration
                ? List.copyOf(live(registration.getContacts(), System.currentTimeMillis()).keySet())
                : List.of();
    }

    private static Map<String, Long> live(Object stored, long now) {
        Map<String, Long> contacts = new HashMap<>();
        if (stored instanceof Map<?, ?> map) {
            map.forEach((contact, expiry) -> {
                if ((Long) expiry > now) {
                    contacts.put((String) contact, (Long) expiry);
                }
            });
        }
        return contacts;
    }

    private static Method contactsGetter() {
        try {
            return RegistrationProfile.class.getDeclaredMethod("getContacts");
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
