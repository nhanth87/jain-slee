/*
 * micro-jainslee 1.1.0 -- example application (example-quarkus-ussdgw)
 */

package com.example.ussddemo.quarkus.bootstrap;

import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.ra.httpserver.collab.HttpServerSessionStore;

/**
 * Bridge between the CDI bootstrap and pooled SBBs.
 * The bootstrap implements this and injects itself into SBBs at creation time,
 * replacing the static {@code EmbeddedUssdMain.*} calls from the j25 example.
 */
public interface UssdDemoContext {

    MicroSleeContainer container();

    String tierFor(String msisdn);

    void completeSession(String sessionId, String responseText);

    void failSession(String sessionId, String message);

    String ss7EntityId(String sessionId);

    void releaseSession(String sessionId);

    void openSession(String sessionId, String callbackUrl);

    /** {@code null} when the session is unknown. */
    HttpServerSessionStore.SessionSnapshot session(String sessionId);
}
