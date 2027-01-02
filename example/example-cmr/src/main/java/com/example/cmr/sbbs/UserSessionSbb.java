/*
 * micro-jainslee example :: CMR
 */
package com.example.cmr.sbbs;

import com.example.cmr.events.user.UserLoginEvent;
import com.example.cmr.events.user.UserSessionExpiredEvent;
import com.example.cmr.profile.CmrProfiles;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.SbbAnnotation;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Tracks admin sessions for audit and dashboard metrics. JWTs are stateless
 * (validated by {@code JwtAuthRa}), so this SBB is not on the auth critical
 * path — it observes {@code UserLogin}/{@code UserSessionExpired} to keep a
 * live count and an audit trail, the CMR analogue of a telecom dialog SBB.
 * The sessions are user data and live in {@link CmrProfiles}, not here.
 */
@SbbAnnotation(name = "UserSessionSbb", vendor = "cmr", version = "1.0")
public final class UserSessionSbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(UserSessionSbb.class);

    private volatile SbbContext context;

    @Override
    public void setSbbContext(SbbContext context) {
        this.context = context;
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        if (event instanceof UserLoginEvent e) {
            CmrProfiles.sessionOpened(context.getProfileFacility(), e.username(), e.sessionId(), e.ttlSeconds());
            LOG.info("[session] login user={} ip={} ttl={}s active={}",
                    e.username(), e.remoteIp(), e.ttlSeconds(),
                    CmrProfiles.activeSessions(context.getProfileFacility()));
        } else if (event instanceof UserSessionExpiredEvent e) {
            CmrProfiles.sessionClosed(context.getProfileFacility(), e.username(), e.sessionId());
            LOG.info("[session] expired user={} active={}", e.username(),
                    CmrProfiles.activeSessions(context.getProfileFacility()));
        }
    }
}
