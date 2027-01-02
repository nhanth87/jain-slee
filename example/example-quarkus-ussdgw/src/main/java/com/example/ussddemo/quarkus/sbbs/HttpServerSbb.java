/*
 * micro-jainslee 1.1.0 -- example application (example-quarkus-ussdgw)
 */

package com.example.ussddemo.quarkus.sbbs;

import com.example.ussddemo.quarkus.bootstrap.UssdSubscriberProfile;
import com.example.ussddemo.quarkus.events.HttpUssdBeginEvent;
import com.example.ussddemo.quarkus.events.Ss7UssdBeginEvent;
import com.example.ussddemo.quarkus.events.UssdResponseEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.NullActivity;
import com.microjainslee.api.ProfileID;
import com.microjainslee.api.ProfileLocalObject;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.core.SimpleSbbLocalObject;
import com.microjainslee.ra.httpclient.command.HttpCallbackCommand;
import com.microjainslee.ra.httpserver.collab.HttpServerSessionStore;
import com.microjainslee.ra.httpserver.command.HttpServerCommand;
import com.microjainslee.ra.httpserver.events.HttpWebRequestEvent;

import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GW-facing HTTP entry SBB. Receives {@link HttpUssdBeginEvent} from the
 * HTTP ingress RA, performs subscriber profile lookup, acquires the SS7
 * ingress entity for the session, and routes {@link Ss7UssdBeginEvent}.
 *
 * <p>Registered at runtime via {@code registerSbbType} — not APT auto-deployed.
 * Uses vendor-ras {@code HttpServerResourceAdaptor} via the endpoint pattern.
 */
public final class HttpServerSbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(HttpServerSbb.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final MicroSleeContainer container;
    private volatile SbbContext context;

    /** GOAL 1-5 — injected HTTP server RA command port (vendor-ras endpoint name). */
    @InjectRa(name = "http-server-ra")
    private volatile RaCommandPort httpCommandPort;

    private final com.example.ussddemo.quarkus.bootstrap.UssdDemoContext demoContext;

    public HttpServerSbb(MicroSleeContainer container) {
        this(container, null);
    }

    public HttpServerSbb(MicroSleeContainer container,
                         com.example.ussddemo.quarkus.bootstrap.UssdDemoContext demoContext) {
        this.container = container;
        this.demoContext = demoContext;
    }

    /** Gives access to the facilities; the container sets it before the first event. */
    @Override
    public void setSbbContext(SbbContext context) {
        this.context = context;
    }

    @Override
    public void sbbCreate() {
        LOG.debug("HttpServerSbb created");
    }

    @Override
    public void sbbActivate() {
        LOG.debug("HttpServerSbb activated");
    }

    @Override
    public void sbbPassivate() {
    }

    @Override
    public void sbbRemove() {
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        if (event instanceof HttpUssdBeginEvent) {
            onHttpBegin((HttpUssdBeginEvent) event, aci);
        } else if (event instanceof HttpWebRequestEvent req) {
            onHttpWebRequest(req);
        } else if (event instanceof UssdResponseEvent) {
            onUssdResponse((UssdResponseEvent) event, aci);
        }
    }

    /** The HTTP activity ends with its answer, so the USSD dialogue gets an activity of its own. */
    private void onHttpWebRequest(HttpWebRequestEvent req) {
        String path = req.getPath();
        LOG.info("[HTTP-server] RA web request session={} {} {}", req.getSessionId(), req.getMethod(), path);
        if ("GET".equalsIgnoreCase(req.getMethod()) && path.startsWith("/api/ussd/sessions/")) {
            replyWithSession(req, path.substring("/api/ussd/sessions/".length()));
            return;
        }
        if (!"POST".equalsIgnoreCase(req.getMethod())
                || !("/api/ussd/begin".equals(path) || "/api/ussd/begin-callback".equals(path))) {
            reply(req, 404, Map.of("error", "not found"));
            return;
        }
        Map<?, ?> body = null;
        try {
            body = JSON.readValue(req.getBody() == null ? "" : req.getBody(), Map.class);
        } catch (JsonProcessingException e) {
            LOG.warn("[HTTP-server] body of session={} is not JSON", req.getSessionId());
        }
        if (body == null || !(body.get("msisdn") instanceof String msisdn) || msisdn.isBlank()) {
            reply(req, 400, Map.of("error", "msisdn is required"));
            return;
        }
        String ussdString = body.get("ussdString") instanceof String text ? text : "";
        String callbackUrl = req.getQueryParam("callbackUrl");
        if (callbackUrl == null && body.get("callbackUrl") instanceof String url) {
            callbackUrl = url;
        }

        String sessionId = "ussd-" + req.getSessionId();
        demoContext.openSession(sessionId, callbackUrl);
        reply(req, 202, Map.of("sessionId", sessionId, "status", "PROCESSING"));
        container.routeEvent(new HttpUssdBeginEvent(sessionId, msisdn, ussdString, callbackUrl),
                container.createNullActivity(sessionId));
    }

    private void reply(HttpWebRequestEvent req, int status, Map<String, String> body) {
        httpCommandPort.sendCommand(new HttpServerCommand.HttpResponseCommand(
                req.getSessionId(), status, "application/json", json(body)));
    }

    private static String json(Map<String, String> body) {
        try {
            return JSON.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void replyWithSession(HttpWebRequestEvent req, String sessionId) {
        HttpServerSessionStore.SessionSnapshot session = demoContext.session(sessionId);
        if (session == null) {
            reply(req, 404, Map.of("error", "unknown session"));
            return;
        }
        Map<String, String> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("status", session.getStatus());
        if (session.getResponseText() != null) {
            body.put("responseText", session.getResponseText());
        }
        if (session.getErrorMessage() != null) {
            body.put("errorMessage", session.getErrorMessage());
        }
        reply(req, 200, body);
    }

    private void onHttpBegin(HttpUssdBeginEvent event, ActivityContextInterface aci) {
        try {
            String tier = lookupTier(event.getMsisdn());
            LOG.info("[HTTP-server] begin session={} msisdn={} tier={}",
                    event.getSessionId(), event.getMsisdn(), tier);

            String ss7Id = "Ss7UssdIngress/" + event.getSessionId();
            SimpleSbbLocalObject ss7Lo = container.acquireEntity(ss7Id, Ss7UssdIngressSbb.class);
            ss7Lo.setPriority(10);
            Ss7UssdIngressSbb ss7Sbb = (Ss7UssdIngressSbb) ss7Lo.getSbb();
            ss7Sbb.bindSelf(ss7Lo);
            ss7Sbb.initCmp(event.getSessionId(), event.getMsisdn(), tier);
            container.attach(event.getSessionId(), ss7Lo);

            container.routeEvent(new Ss7UssdBeginEvent(
                    event.getSessionId(), event.getMsisdn(), event.getUssdString(), tier), aci);
        } catch (RuntimeException e) {
            LOG.error("HTTP begin handling failed for session={}", event.getSessionId(), e);
            LOG.warn("Session {} failed: {}", event.getSessionId(), e.getMessage());
        }
    }

    private void onUssdResponse(UssdResponseEvent event, ActivityContextInterface aci) {
        LOG.info("[HTTP-server] USSD response ready session={}", event.getSessionId());
        if (demoContext != null) {
            // Mark the session COMPLETED in the shared store BEFORE releasing
            // the entities — this is what the HTTP status/callback endpoints
            // read. Without it the session stays PROCESSING forever.
            demoContext.completeSession(event.getSessionId(), event.getResponseText());
        }
        LOG.info("Session {} completed with response: {}", event.getSessionId(), event.getResponseText());
        container.releaseEntity("Ss7UssdIngress/" + event.getSessionId());
        if (aci.getActivity() instanceof NullActivity call) {
            call.endActivity();     // the SLEE removes this entity with it
        }
    }

    /** User data lives in the Profile: with shared profiles it is the same on every node. */
    private String lookupTier(String msisdn) {
        ProfileLocalObject row = context.getProfileFacility()
                .getProfile(new ProfileID(UssdSubscriberProfile.TABLE_NAME, msisdn));
        return row != null && row.getProfile() instanceof UssdSubscriberProfile sub ? sub.getTier() : "STANDARD";
    }

    /**
     * GOAL 1-5 — publish an HTTP callback through the injected RA command port.
     */
    public void publishCallback(String sessionId, String responseText, String callbackUrl) {
        RaCommandPort port = this.httpCommandPort;
        if (port == null) {
            LOG.warn("[HTTP-server] httpCommandPort not injected yet");
            return;
        }
        port.sendCommand(new HttpCallbackCommand.CallbackRequest(sessionId, callbackUrl, responseText));
        LOG.debug("[HTTP-server] Callback command queued for session={}", sessionId);
    }
}
