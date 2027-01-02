/*
 * micro-jainslee 1.1.0 -- example application (example-embedded-j25-ussdgw)
 */

package com.example.ussddemo;

import com.example.ussddemo.events.GrpcMenuRequestEvent;
import com.example.ussddemo.events.GrpcMenuResponseEvent;
import com.example.ussddemo.events.HttpUssdBeginEvent;
import com.example.ussddemo.events.Ss7UssdBeginEvent;
import com.example.ussddemo.events.UssdResponseEvent;
import com.example.ussddemo.sbbs.GrpcClientSbb;
import com.example.ussddemo.sbbs.HttpServerSbb;
import com.example.ussddemo.sbbs.Ss7UssdIngressSbb;
import com.microjainslee.api.ProfileAlreadyExistsException;
import com.microjainslee.api.ProfileFacility;
import com.microjainslee.api.ProfileLocalObject;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.ra.grpc.GrpcActivityContextLookup;
import com.microjainslee.ra.grpc.GrpcMenuCommand;
import com.microjainslee.ra.grpc.GrpcMenuEventFactory;
import com.microjainslee.ra.grpc.GrpcMenuRaEndpoint;
import com.microjainslee.ra.grpc.GrpcMenuResourceAdaptor;
import com.microjainslee.ra.grpc.GrpcMenuUpstream;
import com.microjainslee.ra.grpc.GrpcMenuUpstreamResult;
import com.microjainslee.ra.httpclient.HttpCallbackClientRa;
import com.microjainslee.ra.httpclient.HttpCallbackRaEndpoint;
import com.microjainslee.ra.httpserver.HttpServerRaEndpoint;
import com.microjainslee.ra.httpserver.HttpServerResourceAdaptor;
import com.microjainslee.ra.prometheus.PrometheusResourceAdaptor;
import com.microjainslee.ra.prometheus.PrometheusRaEndpoint;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Wires vendor resource adaptors, pooled SBB types, and seeded
 * subscriber profiles into the embedded container.
 */
public final class EmbeddedUssdBootstrap {

    private static final Logger LOG = LogManager.getLogger(EmbeddedUssdBootstrap.class);

    public static final String HTTP_SERVER_RA = "http-server-ra";
    public static final String HTTP_CALLBACK_RA = "httpCallbackRa";
    public static final String GRPC_MENU_RA = "grpc-menu-ra";

    private final MicroSleeContainer container;
    private final UssdDemoRuntime runtime;
    private final ConcurrentHashMap<String, String> callbackUrls = new ConcurrentHashMap<>();

    private HttpServerRaEndpoint httpServerEndpoint;
    private HttpCallbackRaEndpoint httpCallbackEndpoint;
    private GrpcMenuRaEndpoint grpcMenuEndpoint;

    public EmbeddedUssdBootstrap(MicroSleeContainer container, UssdDemoRuntime runtime) {
        this.container = container;
        this.runtime = runtime;
    }

    public void install(int httpPort, String grpcHost, int grpcPort) {
        seedProfiles();
        registerSbbTypes();
        wireHttpServerRa(httpPort);
        wireHttpCallbackRa();
        wireGrpcMenuRa(grpcHost, grpcPort);
        wirePrometheusRa();
        bindEventMappings();
        LOG.info("Embedded USSD bootstrap complete (httpPort={}, grpc={}:{})", httpPort, grpcHost, grpcPort);
    }

    public void shutdown() {
        if (grpcMenuEndpoint != null) { grpcMenuEndpoint.deactivate(); }
        if (httpCallbackEndpoint != null) { httpCallbackEndpoint.deactivate(); }
        if (httpServerEndpoint != null) { httpServerEndpoint.deactivate(); }
        // the gRPC channel is owned + shut down by the RA (deactivate above).
    }

    public String ss7EntityId(String sessionId) { return "Ss7UssdIngress/" + sessionId; }

    public void storeCallbackUrl(String sessionId, String callbackUrl) {
        if (callbackUrl != null && !callbackUrl.isEmpty()) callbackUrls.put(sessionId, callbackUrl);
    }
    public String callbackUrlFor(String sessionId) { return callbackUrls.get(sessionId); }

    public void releaseSession(String sessionId) {
        container.releaseEntity(ss7EntityId(sessionId));
        callbackUrls.remove(sessionId);
    }

    private void registerSbbTypes() {
        container.registerSbbType(Ss7UssdIngressSbb.class, () -> new Ss7UssdIngressSbb.$Concrete(container, this, runtime));
        container.registerSbbType(GrpcClientSbb.class, () -> new GrpcClientSbb(container, this));
        container.registerSbbType(HttpServerSbb.class, () -> new HttpServerSbb(container, this));
        LOG.info("Registered pooled SBB types: Ss7UssdIngress, GrpcClient, HttpServer");
    }

    private void seedProfiles() {
        ProfileFacility facility = container.getProfileFacility();
        facility.createProfileTable(UssdSubscriberProfile.TABLE_NAME, UssdSubscriberProfile.class);
        seedSubscriber(facility, "251911000001", "GOLD");
        seedSubscriber(facility, "251911000002", "SILVER");
        LOG.info("Seeded {} subscriber profiles", 2);
    }

    private void seedSubscriber(ProfileFacility facility, String msisdn, String tier) {
        try {
            ProfileLocalObject plo = facility.createProfile(
                    UssdSubscriberProfile.TABLE_NAME, msisdn, UssdSubscriberProfile.class);
            UssdSubscriberProfile sub = (UssdSubscriberProfile) plo.getProfile();
            sub.setMsisdn(msisdn);
            sub.setTier(tier);
        } catch (ProfileAlreadyExistsException e) {
            LOG.info("Subscriber {} exists already, e.g. seeded by another node", msisdn);
        }
    }

    private void wireHttpServerRa(int port) {
        HttpServerResourceAdaptor ra = new HttpServerResourceAdaptor();
        ra.setPort(port);
        httpServerEndpoint = new HttpServerRaEndpoint(ra);
        container.registerRa(httpServerEndpoint, httpServerEndpoint);
        LOG.info("HTTP server RA wired on port {}", port);
    }

    private void wireHttpCallbackRa() {
        HttpCallbackClientRa ra = new HttpCallbackClientRa();
        httpCallbackEndpoint = new HttpCallbackRaEndpoint(ra);
        container.registerRa(httpCallbackEndpoint, httpCallbackEndpoint);
        LOG.info("HTTP callback RA wired");
    }

    private void wireGrpcMenuRa(String host, int port) {
        GrpcMenuResourceAdaptor ra = new GrpcMenuResourceAdaptor();
        grpcMenuEndpoint = new GrpcMenuRaEndpoint(ra);
        // Transport lives in the RA: it owns the ManagedChannel for host:port.
        // The app only builds its generated stub from the RA-provided channel.
        grpcMenuEndpoint.setTarget(host, port);

        GrpcMenuUpstream upstream = (msisdn, ussdString, sessionId) -> {
            var req = com.example.ussddemo.grpc.proto.MenuRequest.newBuilder()
                    .setMsisdn(msisdn).setUssdString(ussdString).setSessionId(sessionId == null ? "" : sessionId).build();
            var stub = com.example.ussddemo.grpc.proto.UssdMenuServiceGrpc.newBlockingStub(grpcMenuEndpoint.channel())
                    .withDeadlineAfter(5_000, TimeUnit.MILLISECONDS);
            try {
                var resp = stub.resolveMenu(req);
                return new GrpcMenuUpstreamResult() {
                    public String getSessionId() { return resp.getSessionId(); }
                    public String getStatus() { return resp.getStatus(); }
                    public String getMenuText() { return resp.getMenuText(); }
                    public String getError() { return resp.getError(); }
                };
            } catch (StatusRuntimeException e) {
                Status s = e.getStatus();
                String err = s.getCode() + ": " + s.getDescription();
                return new GrpcMenuUpstreamResult() {
                    public String getSessionId() { return sessionId; }
                    public String getStatus() { return "ERR"; }
                    public String getMenuText() { return null; }
                    public String getError() { return err; }
                };
            }
        };

        GrpcMenuEventFactory eventFactory = new GrpcMenuEventFactory() {
            public SleeEvent createRequestEvent(String sessionId, String msisdn, String ussdString) {
                return new GrpcMenuRequestEvent(sessionId, msisdn, ussdString);
            }
            public SleeEvent createResponseEvent(String sessionId, String status, String menuText, String error) {
                return new GrpcMenuResponseEvent(sessionId, status, menuText, error);
            }
        };

        GrpcActivityContextLookup lookup = sessionId -> container.getActivityContextNamingFacility().lookup(sessionId);

        grpcMenuEndpoint.setGrpcMenuUpstream(upstream);
        grpcMenuEndpoint.setEventFactory(eventFactory);
        grpcMenuEndpoint.setActivityContextLookup(lookup);
        container.registerRa(grpcMenuEndpoint, grpcMenuEndpoint);
        LOG.info("gRPC menu RA wired to {}:{} (channel owned by RA)", host, port);
    }

    private void wirePrometheusRa() {
        var prometheusRa = new PrometheusResourceAdaptor();
        prometheusRa.setPort(9090);
        var prometheusEndpoint = new PrometheusRaEndpoint(prometheusRa);
        container.registerRa(prometheusEndpoint);
        LOG.info("Prometheus exporter RA registered on port {}", prometheusRa.port());
    }

    private void bindEventMappings() {
        container.mapEventToSbb(HttpUssdBeginEvent.class, "HttpServerSbb");
        container.mapEventToSbb(com.microjainslee.ra.httpserver.events.HttpWebRequestEvent.class, "HttpServerSbb");
        container.mapEventToSbb(Ss7UssdBeginEvent.class, "Ss7UssdIngress");
        container.mapEventToSbb(GrpcMenuRequestEvent.class, "GrpcClientSbb");
        container.mapEventToSbb(GrpcMenuResponseEvent.class, "Ss7UssdIngress");
        container.mapEventToSbb(UssdResponseEvent.class, "HttpServerSbb");
        LOG.info("Event-to-SBB mappings bound");
    }

}
