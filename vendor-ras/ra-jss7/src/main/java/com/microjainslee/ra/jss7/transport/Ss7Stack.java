/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */

package com.microjainslee.ra.jss7.transport;

import com.microjainslee.ra.jss7.Ss7RaConfig;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.restcomm.protocols.ss7.cap.api.CAPProvider;
import org.restcomm.protocols.ss7.config.Ss7Config;
import org.restcomm.protocols.ss7.config.Ss7StackBuilder;
import org.restcomm.protocols.ss7.map.api.MAPProvider;
import org.restcomm.protocols.ss7.sccp.SccpProvider;
import org.restcomm.protocols.ss7.tcap.api.TCAPProvider;

import org.mobicents.protocols.api.Association;
import org.mobicents.protocols.api.IpChannelType;
import org.mobicents.protocols.api.Management;
import org.mobicents.protocols.sctp.fstack.FstackSctpManagementImpl;
import org.mobicents.protocols.sctp.spi.AdaptiveSendController;
import org.mobicents.protocols.sctp.spi.SctpCongestionSample;
import org.restcomm.protocols.ss7.m3ua.As;
import org.restcomm.protocols.ss7.m3ua.AspFactory;
import org.restcomm.protocols.ss7.m3ua.impl.M3UAManagementImpl;
import org.restcomm.protocols.ss7.sccp.RemoteSignalingPointCode;
import org.restcomm.protocols.ss7.sccp.impl.RemoteSignalingPointCodeImpl;
import org.restcomm.protocols.ss7.sccp.LongMessageRule;
import org.restcomm.protocols.ss7.sccp.LongMessageRuleType;
import org.restcomm.protocols.ss7.sccp.Router;
import org.restcomm.protocols.ss7.sccp.SccpResource;
import org.restcomm.protocols.ss7.sccp.impl.SccpStackImpl;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bootstraps and owns the full RestComm jSS7 protocol stack for the RA:
 * <pre>SCTP (F-Stack default / Netty JVM oracle) → M3UA → SCCP (+ext) → TCAP → MAP / CAP</pre>
 *
 * <p>Delegates the actual bootstrap to jSS7's {@code ss7-config} module
 * ({@link Ss7StackBuilder}) — the same JSON-config-driven compiler proven by
 * the jSS7 {@code map/load} test harness (USSD + MO/MT-SMS load tests). This
 * class only translates the RA's flat {@link Ss7RaConfig} into the neutral
 * {@link Ss7Config} model and re-exposes the provider accessors the listener
 * adapters / outbound sender use; it no longer hand-rolls the SCTP/M3UA/SCCP
 * wiring itself.</p>
 *
 * <p>{@link Ss7RaConfig} describes a single association / single AS / single
 * local point-code topology (one signalling relationship per RA instance),
 * always dialing out as an SCTP client — matching this RA's original
 * behavior. It also assumes a symmetric local/remote SSN (jSS7's typical
 * topology): {@link Ss7RaConfig#localSsn()} drives both the TCAP local SSN
 * and the auto-derived remote SSN at the peer point code. Deployments needing
 * asymmetric SSNs or a multi-link topology should build a richer
 * {@link Ss7Config} directly instead of going through {@link Ss7RaConfig}.</p>
 *
 * <h2>Multi-node OTID ranges</h2>
 * <p>When several RA JVMs share a signalling identity (or must never collide
 * local OTIDs), partition {@link Ss7Config.Tcap#dialogIdRangeStart()} /
 * {@link Ss7Config.Tcap#dialogIdRangeEnd()} per node with <em>non-overlapping</em>
 * ranges. Flat {@link Ss7RaConfig} now exposes {@code dialogIdRangeStart/End}
 * (default {@code 0,0} = jSS7 defaults). Production n-n deployments should set
 * non-overlapping ranges. TCAP CONTINUE after RA death still requires jSS7
 * export/import — see {@code docs/adr/0001-ss7-ra-nn-tcap-failover.md}.</p>
 *
 * <h2>Link status</h2>
 * <p>{@link #isStarted()} is local lifecycle only. Peer route readiness is
 * {@link #isSignalingRouteReady()} / RA {@code isM3uaRouteReady()}.</p>
 */
public final class Ss7Stack {

    private static final Logger LOG = LogManager.getLogger(Ss7Stack.class);

    private final Ss7RaConfig flatCfg;     // nullable when built from full Ss7Config
    private final Ss7Config fullCfg;       // nullable when built from flat Ss7RaConfig

    /** Other nodes' links this node may take over; wired at start, started only on takeover. */
    private final List<StandbyLink> standbyLinks;
    private final java.util.Set<String> activatedStandby = new java.util.HashSet<>();
    private volatile Map<String, StandbyLink> managedLinks = Map.of();
    private volatile boolean leasedEndpoints;

    private org.restcomm.protocols.ss7.config.Ss7Stack delegate;
    private volatile boolean started;
    private volatile AdaptiveSendController congestion = AdaptiveSendController.disabled();
    private volatile StpCongestionBridge congestionBridge;

    /**
     * Flat single-link path. The other entries of {@link Ss7RaConfig#allLocalEndpoints()}
     * become standby links to the same peer ({@link #standbyLinksFor(Ss7RaConfig)}).
     */
    public Ss7Stack(Ss7RaConfig cfg) {
        this.flatCfg = cfg;
        this.fullCfg = null;
        this.standbyLinks = standbyLinksFor(cfg);
    }

    /** Multi-link / multi-AS topology — preferred production path. */
    public Ss7Stack(Ss7Config cfg) {
        this(cfg, List.of());
    }

    /**
     * Multi-link topology plus the links of other cluster nodes this node may take
     * over (SCTP endpoint failover). A standby link must not repeat a configured link
     * name or local endpoint.
     */
    public Ss7Stack(Ss7Config cfg, List<StandbyLink> standbyLinks) {
        this.flatCfg = null;
        this.fullCfg = cfg;
        this.standbyLinks = List.copyOf(standbyLinks);
        validateStandbyLinks(cfg, this.standbyLinks);
    }

    // ── provider accessors (used by listener adapters / outbound sender) ──
    public TCAPProvider tcapProvider() { return delegate.tcapProvider(); }
    public SccpProvider sccpProvider() { return delegate.sccpProvider(); }
    public MAPProvider mapProvider()   { return delegate.mapProvider(); }
    public CAPProvider capProvider()   { return delegate.capProvider(); }
    /** Stack bootstrap completed — **not** peer route-ready (see {@link #isSignalingRouteReady()}). */
    public boolean isStarted()         { return started; }
    public Ss7Config resolvedConfig()  { return fullCfg != null ? fullCfg : toSs7Config(flatCfg); }

    /**
     * True when outbound MAP/CAP can route: at least one SCTP association is up
     * and at least one M3UA AS is ACTIVE. Local LISTEN or {@link #isStarted()} alone
     * is insufficient.
     */
    public boolean isSignalingRouteReady() {
        if (!started || delegate == null) {
            return false;
        }
        try {
            Management sctp = delegate.sctpManagement();
            boolean assocUp = false;
            if (sctp != null) {
                for (Association a : sctp.getAssociations().values()) {
                    if (a.isConnected() || a.isUp()) {
                        assocUp = true;
                        break;
                    }
                }
            }
            if (!assocUp) {
                return false;
            }
            M3UAManagementImpl m3ua = delegate.m3uaManagement();
            if (m3ua == null) {
                return false;
            }
            for (As as : m3ua.getAppServers()) {
                if (as.getState() != null && "ACTIVE".equalsIgnoreCase(as.getState().getName())) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * Per-link truth, for the admin status page and for deciding <em>which</em> link
     * died. {@link #isSctpAssociationUp()} answers "any association up", which on a
     * multi-link host hides one dead link behind another healthy one — exactly how the
     * 2026-10-01 outage stayed invisible: the kernel socket for the link carrying the
     * HLR routes was stale inside jSS7 while another association reported up.
     *
     * <p>Each entry: {@code name}, {@code started}, {@code connected}, {@code up},
     * {@code local}, {@code peer}. Pure read of jSS7 state; no recovery side effects.
     */
    public java.util.List<java.util.Map<String, Object>> associationDetails() {
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        if (!started || delegate == null) {
            return out;
        }
        try {
            Management sctp = delegate.sctpManagement();
            if (sctp == null) {
                return out;
            }
            for (Association a : sctp.getAssociations().values()) {
                java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                put(m, "name", a.getName());
                put(m, "started", a.isStarted());
                put(m, "connected", a.isConnected());
                put(m, "up", a.isUp());
                put(m, "peer", a.getPeerAddress() + ":" + a.getPeerPort());
                out.add(m);
            }
        } catch (RuntimeException ex) {
            // Health reporting must never throw.
        }
        return out;
    }

    /** Per-application-server state (M3UA), same purpose: name + FSM state per AS. */
    public java.util.List<java.util.Map<String, Object>> applicationServerDetails() {
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        if (!started || delegate == null) {
            return out;
        }
        try {
            M3UAManagementImpl m3ua = delegate.m3uaManagement();
            if (m3ua == null) {
                return out;
            }
            for (As as : m3ua.getAppServers()) {
                java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                put(m, "name", as.getName());
                put(m, "state", as.getState() == null ? null : as.getState().getName());
                // The AS→links mapping is what lets the GMLC tell WHICH link to restart:
                // a link can be "connected" while its AS never reaches ACTIVE.
                java.util.List<String> links = linksOf(as.getName());
                if (!links.isEmpty()) {
                    m.put("links", links);
                }
                out.add(m);
            }
        } catch (RuntimeException ex) {
            // Health reporting must never throw.
        }
        return out;
    }

    /** Configured SCTP links carried by this application server. */
    public List<String> linksOf(String asName) {
        List<String> out = new ArrayList<>();
        Ss7Config cfg = fullCfg;
        if (cfg == null || cfg.m3ua() == null || cfg.m3ua().as() == null || asName == null) {
            return out;
        }
        for (Ss7Config.As as : cfg.m3ua().as()) {
            if (as != null && asName.equals(as.name()) && as.links() != null) {
                out.addAll(as.links());
            }
        }
        return out;
    }

    private static void put(java.util.Map<String, Object> m, String key, Object value) {
        if (value != null) {
            m.put(key, value);
        }
    }

    /**
     * Result of a per-link recovery. {@code ok} means the link came back on its own:
     * association connected AND its application server ACTIVE within the timeout.
     */
    public record LinkRestart(String link, boolean ok, String detail, long elapsedMs,
                              boolean associationUp, boolean asActive, String applicationServer) { }

    /** Configured SCTP link names, for admin UI and error messages. */
    public List<String> linkNames() {
        List<String> out = new ArrayList<>();
        Ss7Config cfg = fullCfg;
        if (cfg == null || cfg.sctp() == null || cfg.sctp().links() == null) {
            return out;
        }
        for (Ss7Config.Link link : cfg.sctp().links()) {
            if (link != null && link.name() != null) {
                out.add(link.name());
            }
        }
        return out;
    }

    /** M3UA application server that rides this SCTP link, or {@code null} if none. */
    public String applicationServerFor(String linkName) {
        Ss7Config cfg = fullCfg;
        if (cfg == null || cfg.m3ua() == null || cfg.m3ua().as() == null) {
            return null;
        }
        for (Ss7Config.As as : cfg.m3ua().as()) {
            if (as == null || as.links() == null) {
                continue;
            }
            for (String link : as.links()) {
                if (linkName.equals(link)) {
                    return as.name();
                }
            }
        }
        return null;
    }

    /**
     * Bounce ONE SCTP link in place: stop that association and start it again.
     *
     * <p>Deliberately narrow, because the obvious wider versions were tried on the lab
     * host on 2026-10-01 and both broke the stack:
     * <ul>
     *   <li><b>No removeAssociation / addAssociation.</b> jSS7 wants a stop before the
     *       remove ("Association name=%s is started. Stop before removing") and then
     *       refuses the add with "Already has association". Worse, the attempt wrote a
     *       junk entry ({@code 127.0.0.1}) into
     *       {@code configs/ss7-persist/ra-jss7-sctp_sctp.xml}, and the next boot loaded
     *       that file and died with an NPE in {@code addServerAssociation}. A failed
     *       recovery must never leave the stack unable to start.</li>
     *   <li><b>No {@code m3ua.stop()} / {@code m3ua.start()}.</b> Rebinding the ASPs
     *       re-created every association from jSS7's own M3UA state, renamed one of them
     *       and left {@code ss7.live=false} stack-wide. The ASP keeps its listener on
     *       the same Association object here, so no rebind is needed at all.</li>
     * </ul>
     *
     * <p>What this preserves: the Association object, its name, its ASP binding, the
     * other links' sockets, and every protocol layer above (TCAP/SCCP/MAP). Only that
     * one link's socket is re-established — which is what a full stack re-wire cannot
     * offer while the other links are carrying traffic.
     *
     * <p>Known limit: when the Association <em>object</em> is the stale part (the
     * 2026-10-01 failure mode, kernel ESTABLISHED + "Association is not started"), an
     * in-place bounce cannot replace it — use {@link #replaceAssociation} instead,
     * which swaps the object under the same name (needs jSS7 with
     * {@code M3UAManagement.rebindAsp}). See {@code docs/ss7-per-link-restart.md}.
     *
     * @param timeoutMs how long to wait for the link to come back
     */
    public LinkRestart restartAssociation(String name, int timeoutMs) {
        long t0 = System.nanoTime();
        if (leasedEndpoints) {
            return restart(name, "endpoint-lease-managed", t0, false, false, null);
        }
        if (!started || delegate == null) {
            return restart(name, "stack-not-started", t0, false, false, null);
        }
        Ss7Config.Link link = linkConfig(name);
        if (link == null) {
            return restart(name, "unknown-link (known: " + linkNames() + ")", t0, false, false, null);
        }
        Management sctp = delegate.sctpManagement();
        M3UAManagementImpl m3ua = delegate.m3uaManagement();
        if (sctp == null || m3ua == null) {
            return restart(name, "sctp/m3ua management unavailable", t0, false, false, null);
        }
        String as = applicationServerFor(name);
        try {
            sctp.stopAssociation(name);
            sctp.startAssociation(name);
            boolean up = awaitLinkUp(sctp, m3ua, name, as, Math.max(500, timeoutMs));
            boolean asActive = as != null && isApplicationServerActive(m3ua, as);
            return restart(name, up ? "bounced-in-place" : "still-down-after-bounce", t0,
                    up, asActive, as);
        } catch (Exception e) {
            LOG.warn("[ra-jss7] per-link bounce of {} failed: {}", name, e.toString());
            return restart(name, "error: " + e, t0, false, false, as);
        }
    }

    private Ss7Config.Link linkConfig(String name) {
        Ss7Config cfg = fullCfg;
        if (cfg == null || cfg.sctp() == null || cfg.sctp().links() == null || name == null) {
            return null;
        }
        for (Ss7Config.Link link : cfg.sctp().links()) {
            if (link != null && name.equals(link.name())) {
                return link;
            }
        }
        return null;
    }

    /**
     * Replace ONE SCTP Association object in place, keeping its name, its ASP binding
     * and every layer above (TCAP/SCCP/MAP). For the failure mode where the object
     * itself is stale — kernel socket dead, "Association is not started", bounce
     * cannot help — and a stack-wide re-wire would drop the healthy links.
     *
     * <p>Order matters, and every step was chosen against a recorded failure:
     * <ol>
     *   <li>Stop the ASP first ({@code stopAsp}), so the ASP FSM is DOWN and no M3UA
     *       timer fires mid-replace.</li>
     *   <li>Snapshot the old object's addresses from the live object (not from config:
     *       SERVER-side associations were accepted, not dialled).</li>
     *   <li>{@code stopAssociation} + {@code removeAssociation} (jSS7 requires the stop
     *       first; the remove only unlinks, it never touches the socket).</li>
     *   <li>Re-add under the <em>same</em> name — CLIENT via {@code addAssociation},
     *       SERVER-side via {@code addServerAssociation} with the old server name.</li>
     *   <li>{@code rebindAsp} while the new object is still stopped (rebind refuses a
     *       started association): the ASP drops the stale object's listener and takes
     *       the new one. Runtime-only — the persist store is never written, because
     *       the association name is unchanged.</li>
     *   <li>{@code startAssociation}: the ASP handshake restarts on the fresh socket;
     *       {@link #awaitLinkUp} waits for association + AS ACTIVE.</li>
     * </ol>
     *
     * @param timeoutMs how long to wait for the link to come back
     */
    public LinkRestart replaceAssociation(String name, int timeoutMs) {
        long t0 = System.nanoTime();
        if (leasedEndpoints) {
            return restart(name, "endpoint-lease-managed", t0, false, false, null);
        }
        if (!started || delegate == null) {
            return restart(name, "stack-not-started", t0, false, false, null);
        }
        if (linkConfig(name) == null) {
            return restart(name, "unknown-link (known: " + linkNames() + ")", t0, false, false, null);
        }
        Management sctp = delegate.sctpManagement();
        M3UAManagementImpl m3ua = delegate.m3uaManagement();
        if (sctp == null || m3ua == null) {
            return restart(name, "sctp/m3ua management unavailable", t0, false, false, null);
        }
        String as = applicationServerFor(name);
        try {
            String aspName = aspFactoryFor(m3ua, name);
            if (aspName == null) {
                return restart(name, "no AspFactory bound to " + name, t0, false, false, as);
            }
            Association old = sctp.getAssociation(name);
            if (old == null) {
                return restart(name, "association object already gone", t0, false, false, as);
            }
            String hostAddress = old.getHostAddress();
            int hostPort = old.getHostPort();
            String peerAddress = old.getPeerAddress();
            int peerPort = old.getPeerPort();
            IpChannelType channel = old.getIpChannelType();
            boolean serverSide = old.getAssociationType()
                    == org.mobicents.protocols.api.AssociationType.SERVER;
            String serverName = old.getServerName();

            m3ua.stopAsp(aspName);
            sctp.stopAssociation(name);
            sctp.removeAssociation(name);
            if (serverSide) {
                sctp.addServerAssociation(peerAddress, peerPort, serverName, name);
            } else {
                sctp.addAssociation(hostAddress, hostPort, peerAddress, peerPort, name, channel, null);
            }
            m3ua.rebindAsp(aspName, name);
            sctp.startAssociation(name);

            boolean up = awaitLinkUp(sctp, m3ua, name, as, Math.max(500, timeoutMs));
            boolean asActive = as != null && isApplicationServerActive(m3ua, as);
            return restart(name, up ? "replaced-object" : "still-down-after-replace", t0,
                    up, asActive, as);
        } catch (Exception e) {
            LOG.warn("[ra-jss7] per-link replace of {} failed: {}", name, e.toString());
            return restart(name, "error: " + e, t0, false, false, as);
        }
    }

    /** AspFactory whose live Association object carries this link name, or null. */
    private static String aspFactoryFor(M3UAManagementImpl m3ua, String linkName) {
        for (org.restcomm.protocols.ss7.m3ua.AspFactory f : m3ua.getAspfactories()) {
            Association a = f.getAssociation();
            if (a != null && linkName.equals(a.getName())) {
                return f.getName();
            }
        }
        return null;
    }

    private boolean awaitLinkUp(Management sctp, M3UAManagementImpl m3ua, String link, String as,
                                long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            boolean assocUp = false;
            try {
                Association a = sctp.getAssociation(link);
                assocUp = a != null && (a.isConnected() || a.isUp());
            } catch (Exception ignored) {
                // not registered yet
            }
            boolean asActive = as == null || isApplicationServerActive(m3ua, as);
            if (assocUp && asActive) {
                return true;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static boolean isApplicationServerActive(M3UAManagementImpl m3ua, String asName) {
        try {
            for (As candidate : m3ua.getAppServers()) {
                if (asName.equals(candidate.getName()) && candidate.getState() != null) {
                    return "ACTIVE".equalsIgnoreCase(candidate.getState().getName());
                }
            }
        } catch (RuntimeException ignored) {
            // health reporting must not throw
        }
        return false;
    }

    private static LinkRestart restart(String link, String detail, long t0, boolean up,
                                       boolean asActive, String as) {
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        LOG.info("[ra-jss7] link restart link={} as={} ok={} assocUp={} asActive={} detail={} ({} ms)",
                link, as, up, up, asActive, detail, ms);
        return new LinkRestart(link, up, detail, ms, up, asActive, as);
    }


    public boolean isSctpAssociationUp() {
        if (!started || delegate == null) {
            return false;
        }
        try {
            Management sctp = delegate.sctpManagement();
            if (sctp == null) {
                return false;
            }
            for (Association a : sctp.getAssociations().values()) {
                if (a.isConnected() || a.isUp()) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public boolean isM3uaAsActive() {
        if (!started || delegate == null) {
            return false;
        }
        try {
            M3UAManagementImpl m3ua = delegate.m3uaManagement();
            if (m3ua == null) {
                return false;
            }
            for (As as : m3ua.getAppServers()) {
                if (as.getState() != null && "ACTIVE".equalsIgnoreCase(as.getState().getName())) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** Underlying ss7-config stack — for admin status (SCTP/M3UA). Null if not started. */
    public org.restcomm.protocols.ss7.config.Ss7Stack underlying() {
        return delegate;
    }

    /**
     * Shared AIMD controller (SCTP ring + M3UA SCON). Never null; disabled before
     * {@link #start()} and after {@link #stop()}.
     */
    public AdaptiveSendController congestionController() {
        return congestion;
    }

    /**
     * MTP3 congestion/status event counters per affected DPC (admin visibility,
     * DESIGN §10.2 P1+P2). Null before the first {@link #start()} and after
     * {@link #stop()}.
     */
    public StpCongestionBridge congestionBridge() {
        return congestionBridge;
    }

    // ── lifecycle ─────────────────────────────────────────────
    public void start() throws Exception { start(false); }

    public synchronized void start(boolean leaseManaged) throws Exception {
        if (started) return;
        Ss7Config built = resolvedConfig();
        leasedEndpoints = leaseManaged;
        List<StandbyLink> deferred = new ArrayList<>();
        if (leaseManaged) {
            for (var link : built.sctp().links()) {
                var servers = built.m3ua().as().stream().filter(as -> as.links().contains(link.name())).toList();
                if (servers.size() != 1) {
                    throw new IllegalArgumentException("Lease-managed link must belong to exactly one AS: " + link.name());
                }
                deferred.add(new StandbyLink(link, servers.getFirst().name()));
            }
            if (deferred.isEmpty()) {
                throw new IllegalArgumentException("No own SCTP endpoints configured");
            }
        }
        deferred.addAll(standbyLinks);
        Map<String, StandbyLink> byEndpoint = new LinkedHashMap<>();
        for (StandbyLink link : deferred) {
            if (byEndpoint.putIfAbsent(link.endpoint(), link) != null) {
                throw new IllegalArgumentException("Duplicate lease endpoint: " + link.endpoint());
            }
        }
        managedLinks = Map.copyOf(byEndpoint);
        LOG.info("[ra-jss7] bootstrapping jSS7 stack: {}",
                fullCfg != null ? "Ss7Config stackName=" + built.stackName() : flatCfg);
        delegate = Ss7StackBuilder.build(leaseManaged ? withoutWireLinks(built) : built);
        try {
            prepareStandbyLinks(delegate, deferred);
            applySccpCongestionPolicy(delegate);
            declarePeerSubsystem(delegate);
            wireCongestionAdaptation(delegate);
        } catch (Exception e) {
            // A standby link that cannot be wired would make the takeover fail at the
            // worst moment; refuse to start instead.
            delegate.stop();
            delegate = null;
            throw e;
        }
        started = true;
        boolean map = built.protocols() != null && Boolean.TRUE.equals(built.protocols().map());
        boolean cap = built.protocols() != null && Boolean.TRUE.equals(built.protocols().cap());
        LOG.info("[ra-jss7] jSS7 stack STARTED (map={} cap={})", map, cap);
    }

    public synchronized void stop() {
        if (!started) return;
        started = false;
        congestion = AdaptiveSendController.disabled();
        congestionBridge = null;
        if (delegate != null) {
            removeStandbyLinks(delegate);
            delegate.stop();
        }
        activatedStandby.clear();
        LOG.info("[ra-jss7] jSS7 stack STOPPED");
    }

    /**
     * Unwire every standby link before the stack stops. jSS7 SCTP management writes its
     * state to {@code <stack>-sctp_sctp.xml} on stop and, on the next start, re-binds each
     * server saved as started — before {@link Ss7StackBuilder} sweeps resources missing
     * from the config. A taken-over endpoint left in that file would be bound again at
     * boot, possibly while its owner is back. After a crash the entry can survive; the
     * builder's orphan sweep then unbinds it right after load.
     */
    private void removeStandbyLinks(org.restcomm.protocols.ss7.config.Ss7Stack stack) {
        if (standbyLinks.isEmpty()) {
            return;
        }
        Management sctp = stack.sctpManagement();
        M3UAManagementImpl m3ua = stack.m3uaManagement();
        for (StandbyLink standby : standbyLinks) {
            String name = standby.link().name();
            try {
                decommission(standby, sctp, m3ua);
                m3ua.unassignAspFromAs(standby.applicationServer(), standby.aspName());
                m3ua.destroyAspFactory(standby.aspName());
                if (sctp.getAssociations().containsKey(name)) {
                    Association assoc = sctp.getAssociations().get(name);
                    if (assoc.isStarted()) {
                        sctp.stopAssociation(name);
                    }
                    sctp.removeAssociation(name);
                }
                if (standby.isServer()) {
                    for (org.mobicents.protocols.api.Server sv : sctp.getServers()) {
                        if (standby.serverName().equals(sv.getName())) {
                            if (sv.isStarted()) {
                                sctp.stopServer(sv.getName());
                            }
                            sctp.removeServer(sv.getName());
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                LOG.warn("[ra-jss7] standby link {} not fully unwired at stop: {}", name, e.toString());
            }
        }
    }

    // ── SCTP endpoint failover (ADR 0007) ─────────────────────

    /** {@code ip:port} of every link this node owns (its configured links). */
    public List<String> ownEndpoints() {
        Ss7Config cfg = fullCfg != null ? fullCfg : toSs7Config(flatCfg);
        List<String> out = new ArrayList<>();
        if (cfg.sctp() != null && cfg.sctp().links() != null) {
            for (Ss7Config.Link link : cfg.sctp().links()) {
                if (link != null && link.local() != null && !out.contains(link.local())) {
                    out.add(link.local());
                }
            }
        }
        return out;
    }

    /** Links of other nodes this node may take over. */
    public List<StandbyLink> standbyLinks() {
        return standbyLinks;
    }

    /** Outcome of {@link #activateStandbyLink(String)}. */
    public enum StandbyActivation { ACTIVATED, ALREADY_ACTIVE, NO_STANDBY_LINK, NOT_STARTED }

    /**
     * Take over the endpoint {@code ip:port}: start the standby link wired for it
     * (SCTP server listen, or client dial-out) and its ASP. Call only after winning
     * the endpoint lease — the previous owner must be gone, or its socket still holds
     * the address and the bind fails.
     *
     * @throws Exception when jSS7 refuses to start the server or the ASP
     */
    public synchronized StandbyActivation activateStandbyLink(String endpoint) throws Exception {
        if (leasedEndpoints) {
            throw new IllegalStateException("Use the lease-managed endpoint lifecycle");
        }
        return activateEndpoint(endpoint);
    }

    public synchronized StandbyActivation activateEndpoint(String endpoint) throws Exception {
        if (!started || delegate == null) {
            return StandbyActivation.NOT_STARTED;
        }
        StandbyLink standby = managedLinks.get(endpoint);
        if (standby == null) {
            return StandbyActivation.NO_STANDBY_LINK;
        }
        if (activatedStandby.contains(standby.link().name())) {
            return StandbyActivation.ALREADY_ACTIVE;
        }
        if (standby.isServer()) {
            // Netty startServer() also starts the server's associations.
            delegate.sctpManagement().startServer(standby.serverName());
        }
        delegate.m3uaManagement().startAsp(standby.aspName());
        activatedStandby.add(standby.link().name());
        LOG.info("[ra-jss7] standby link {} ({} {} -> {}) started for endpoint takeover, AS {}",
                standby.link().name(), standby.isServer() ? "server" : "client",
                standby.endpoint(), standby.link().peer(), standby.applicationServer());
        return StandbyActivation.ACTIVATED;
    }

    public synchronized void deactivateEndpoint(String endpoint) throws Exception {
        StandbyLink link = managedLinks.get(endpoint);
        if (started && link != null) {
            decommission(link, delegate.sctpManagement(), delegate.m3uaManagement());
            activatedStandby.remove(link.link().name());
        }
    }

    private static void decommission(StandbyLink link, Management sctp, M3UAManagementImpl m3ua) throws Exception {
        String name = link.link().name();
        Association assoc = sctp.getAssociation(name);
        if (assoc.isStarted() || assoc.isUp() || assoc.isConnected()) {
            // Abort before stopAsp, which can otherwise begin graceful SCTP shutdown.
            sctp.abortAssociation(name);
        }
        var factory = findAspFactory(m3ua, link.aspName());
        if (factory != null && factory.getStatus()) {
            m3ua.stopAsp(link.aspName());
        }
        if (link.isServer()) {
            for (var server : sctp.getServers()) {
                if (link.serverName().equals(server.getName()) && server.isStarted()) {
                    sctp.stopServer(link.serverName());
                    break;
                }
            }
        }
        if (assoc.isStarted() || assoc.isConnected() || assoc.isUp()) {
            throw new IllegalStateException("SCTP association still up after release: " + name);
        }
    }

    public boolean isEndpointServing(String endpoint) {
        var stack = delegate;
        var link = managedLinks.get(endpoint);
        if (!started || stack == null || link == null) {
            return false;
        }
        var factory = findAspFactory(stack.m3uaManagement(), link.aspName());
        return factory != null && factory.getAssociation() != null && factory.getAssociation().isUp()
                && factory.getAspList().stream().anyMatch(asp -> {
                    var state = asp.getState();
                    return state != null && "ACTIVE".equalsIgnoreCase(state.getName());
                });
    }

    private static AspFactory findAspFactory(M3UAManagementImpl m3ua, String name) {
        return m3ua.getAspfactories().stream().filter(f -> name.equals(f.getName())).findFirst().orElse(null);
    }

    private static Ss7Config withoutWireLinks(Ss7Config cfg) throws java.io.IOException {
        String name = cfg.stackName() + "-leased";
        if (!name.equals(Path.of(name).getFileName().toString())) {
            throw new IllegalArgumentException("Clustered stackName must be a filename");
        }
        // jSS7 reloads generated journals before applying config. Do not replay live endpoints.
        clearGeneratedJournal("sctp.persist.dir", name + "-sctp_sctp.xml");
        clearGeneratedJournal("m3ua.persist.dir", name + "-m3ua_m3ua1.xml");
        var s = cfg.sctp();
        var m = cfg.m3ua();
        var sctp = new Ss7Config.Sctp(s.connectDelay(), s.workerThreads(), s.maxInStreams(), s.maxOutStreams(),
                List.of(), s.backend(), s.mode(), s.dataplane(), s.library(), s.inProcess(), s.sendBuffer(), s.receiveBuffer());
        var as = m.as().stream().map(a -> new Ss7Config.As(a.name(), a.mode(), a.functionality(), a.ipsp(),
                a.exchangeType(), a.routingContext(), a.networkAppearance(), a.minAspActiveForLb(), List.of())).toList();
        var m3ua = new Ss7Config.M3ua(m.heartbeatTime(), m.deliveryThreads(), as, m.routes());
        return new Ss7Config(name, cfg.protocols(), sctp, m3ua, cfg.sccp(), cfg.tcap(), cfg.services());
    }

    private static void clearGeneratedJournal(String property, String filename) throws java.io.IOException {
        Files.deleteIfExists(Path.of(System.getProperty(property, System.getProperty("user.dir")), filename));
    }

    /**
     * Wire every standby link exactly as {@link Ss7StackBuilder} wires a configured one
     * (SCTP server + server association, or client association; ASP created and assigned
     * to its AS) — without starting it. Nothing binds the endpoint until
     * {@link #activateStandbyLink(String)}.
     */
    private void prepareStandbyLinks(org.restcomm.protocols.ss7.config.Ss7Stack stack, List<StandbyLink> deferred)
            throws Exception {
        if (deferred.isEmpty()) {
            return;
        }
        Management sctp = stack.sctpManagement();
        M3UAManagementImpl m3ua = stack.m3uaManagement();
        long nextAspId = 1;
        for (org.restcomm.protocols.ss7.m3ua.AspFactory f : m3ua.getAspfactories()) {
            if (f.getAspId() != null) {
                nextAspId = Math.max(nextAspId, f.getAspId().getAspId() + 1);
            }
        }
        java.util.Set<String> asNames = new java.util.HashSet<>();
        for (As as : m3ua.getAppServers()) {
            asNames.add(as.getName());
        }
        for (StandbyLink standby : deferred) {
            Ss7Config.Link link = standby.link();
            if (!asNames.contains(standby.applicationServer())) {
                throw new IllegalStateException("standby link " + link.name() + " joins AS "
                        + standby.applicationServer() + ", which is not configured on this node");
            }
            IpChannelType channel = "TCP".equalsIgnoreCase(link.channel()) ? IpChannelType.TCP : IpChannelType.SCTP;
            String[] local = splitHostPort(link.local());
            String[] peer = splitHostPort(link.peer());
            String[] extra = link.localSecondary() == null || link.localSecondary().isEmpty()
                    ? null : link.localSecondary().toArray(new String[0]);
            if (standby.isServer()) {
                sctp.addServer(standby.serverName(), local[0], Integer.parseInt(local[1]), channel, extra);
                sctp.addServerAssociation(peer[0], Integer.parseInt(peer[1]), standby.serverName(),
                        link.name(), channel);
            } else {
                sctp.addAssociation(local[0], Integer.parseInt(local[1]), peer[0], Integer.parseInt(peer[1]),
                        link.name(), channel, extra);
            }
            long aspId = link.aspId() != null ? link.aspId() : nextAspId++;
            boolean heartbeat = link.heartbeat() != null && link.heartbeat();
            m3ua.createAspFactory(standby.aspName(), link.name(), aspId, heartbeat);
            m3ua.assignAspToAs(standby.applicationServer(), standby.aspName());
            LOG.info("[ra-jss7] standby link {} wired ({} {} -> {}, AS {}) — not started",
                    link.name(), standby.isServer() ? "server" : "client", link.local(), link.peer(),
                    standby.applicationServer());
        }
    }

    private static void validateStandbyLinks(Ss7Config cfg, List<StandbyLink> standbyLinks) {
        java.util.Set<String> names = new java.util.HashSet<>();
        java.util.Set<String> endpoints = new java.util.HashSet<>();
        if (cfg != null && cfg.sctp() != null && cfg.sctp().links() != null) {
            for (Ss7Config.Link link : cfg.sctp().links()) {
                names.add(link.name());
                endpoints.add(link.local());
            }
        }
        for (StandbyLink s : standbyLinks) {
            if (!names.add(s.link().name())) {
                throw new IllegalArgumentException("standby link name " + s.link().name()
                        + " repeats a configured or standby link");
            }
            if (!endpoints.add(s.endpoint())) {
                throw new IllegalArgumentException("standby link " + s.link().name() + " endpoint "
                        + s.endpoint() + " repeats a configured or standby endpoint");
            }
        }
    }

    /**
     * Flat config: every cluster endpoint other than this node's own dials the same
     * peer from that endpoint — the link the owning node runs — on {@code AS1}.
     */
    static List<StandbyLink> standbyLinksFor(Ss7RaConfig cfg) {
        if (cfg == null) {
            return List.of();
        }
        String own = cfg.resolvedLocalEndpoint();
        List<StandbyLink> out = new ArrayList<>();
        for (String ep : cfg.allLocalEndpoints()) {
            if (ep == null || ep.equals(own)) {
                continue;
            }
            var link = new Ss7Config.Link(
                    "standby-" + ep.replace(':', '-'),
                    ep,
                    cfg.peerIp() + ":" + cfg.peerPort(),
                    List.of(),
                    cfg.ipChannelType().toLowerCase(),
                    "client",
                    null,
                    null,
                    null);
            out.add(new StandbyLink(link, "AS1"));
        }
        return List.copyOf(out);
    }

    private static String[] splitHostPort(String hostPort) {
        int i = hostPort.lastIndexOf(':');
        if (i <= 0 || i == hostPort.length() - 1) {
            throw new IllegalArgumentException("expected ip:port, got " + hostPort);
        }
        return new String[] { hostPort.substring(0, i), hostPort.substring(i + 1) };
    }

    /**
     * Flat {@link Ss7RaConfig} path: the peer's SSN ({@link Ss7RaConfig#remoteSsn()}) as an SCCP
     * remote subsystem on the destination point code. Ss7StackBuilder only derives remote SSNs
     * from the local services, so a peer on another SSN (HLR 6 answering a VLR on 7) was dropped
     * by SCCP: "no Remote SubSystem = 7 resource defined" — the request arrived, the answer never left.
     */
    private void declarePeerSubsystem(org.restcomm.protocols.ss7.config.Ss7Stack stack) throws Exception {
        SccpStackImpl sccp = stack.sccpStack();
        if (flatCfg != null && sccp != null) {
            declarePeerSubsystem(sccp.getSccpResource(), flatCfg);
            allowLongMessages(sccp.getRouter(), flatCfg);
        }
    }

    /**
     * XUDT towards the peer DPC (ITU-T Q.714 §4.1.1 segmentation). Without a long-message rule
     * jSS7 sends UDT only and drops anything larger ("message is too long"): a MAP
     * SendAuthenticationInfo answer with 3 quintuplets never left the HLR. Idempotent.
     */
    static void allowLongMessages(Router router, Ss7RaConfig cfg) throws Exception {
        int dpc = cfg.destinationPointCode();
        for (LongMessageRule rule : router.getLongMessageRules().values()) {
            if (rule.getFirstSpc() <= dpc && dpc <= rule.getLastSpc()) {
                return;
            }
        }
        int id = router.getLongMessageRules().keySet().stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
        router.addLongMessageRule(id, dpc, dpc, LongMessageRuleType.XUDT_ENABLED);
        LOG.info("[ra-jss7] SCCP long messages (XUDT) enabled towards dpc={}", dpc);
    }

    /** Package-visible for unit tests. Idempotent: jSS7 may have reloaded the resource from disk. */
    static void declarePeerSubsystem(SccpResource resource, Ss7RaConfig cfg) throws Exception {
        int dpc = cfg.destinationPointCode();
        int ssn = cfg.remoteSsn();
        if (ssn <= 0 || resource.getRemoteSsn(dpc, ssn) != null) {
            return;
        }
        int id = resource.getRemoteSsns().keySet().stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
        resource.addRemoteSsn(id, dpc, ssn, 0, false);
        LOG.info("[ra-jss7] SCCP remote subsystem declared: dpc={} ssn={}", dpc, ssn);
    }

    /**
     * DESIGN §10.2 (P1+P2): importance-based outgoing overload control. Flat
     * {@link Ss7RaConfig} path only — full-{@link Ss7Config} deployments set the
     * SCCP congestion parameters in their own config. The builder already STARTED
     * the SCCP stack, so both the running-only setter and the remote-SPC baseline
     * can be applied here.
     */
    private void applySccpCongestionPolicy(org.restcomm.protocols.ss7.config.Ss7Stack stack)
            throws Exception {
        if (flatCfg == null) {
            return;
        }
        SccpStackImpl sccp = stack.sccpStack();
        if (sccp == null) {
            return;
        }
        boolean block = flatCfg.congestionControlBlockingOutgoingSccpMessages();
        if (block) {
            // SccpStack interface setter — valid only while the SCCP stack is RUNNING.
            sccp.setCongControl_blockingOutgoingSccpMessages(true);
        }
        int rl = flatCfg.defaultRestrictionLevel();
        if (rl > 0) {
            // Baseline restriction for every auto-derived remote SPC.
            // RemoteSignalingPointCodeImpl.setCurrentRestrictionLevel is the only
            // write path jSS7 exposes (its javadoc says debug-only — acceptable at
            // startup before any traffic; peer TFC still raises levels at runtime).
            for (RemoteSignalingPointCode rspc : sccp.getSccpResource().getRemoteSpcs().values()) {
                if (rspc instanceof RemoteSignalingPointCodeImpl impl) {
                    impl.setCurrentRestrictionLevel(rl);
                }
            }
        }
        if (block || rl > 0) {
            LOG.info("[ra-jss7] SCCP congestion policy applied: blockingOutgoingSccpMessages={} "
                    + "defaultRestrictionLevel={} (drops enforced by jSS7 SccpRoutingControl)",
                    block, rl);
        }
    }

    private void wireCongestionAdaptation(org.restcomm.protocols.ss7.config.Ss7Stack stack) {
        Management sctp = stack.sctpManagement();
        AdaptiveSendController ctl;
        if (sctp instanceof FstackSctpManagementImpl fs) {
            ctl = fs.adaptiveController();
        } else {
            ctl = AdaptiveSendController.createDefault();
            if (sctp != null) {
                sctp.addCongestionListener((assoc, oldLevel, newLevel) ->
                        ctl.noteSample(SctpCongestionSample.ringLevel(0, 0, newLevel)));
            }
        }
        ctl.addReporter(new Log4jCongestionReporter());
        M3UAManagementImpl m3ua = stack.m3uaManagement();
        if (m3ua != null) {
            StpCongestionBridge bridge = new StpCongestionBridge(ctl);
            m3ua.addMtp3UserPartListener(bridge);
            this.congestionBridge = bridge;
        }
        this.congestion = ctl;
    }

    // ── Ss7RaConfig -> Ss7Config translation ───────────────────
    /** Package-visible for unit tests (traffic mode / topology round-trip). */
    static Ss7Config toSs7Config(Ss7RaConfig cfg) {
        String linkName = cfg.associationName();

        var protocols = new Ss7Config.Protocols(cfg.mapEnabled(), cfg.capEnabled(), false);

        String local = cfg.resolvedLocalEndpoint();
        // n-n: each RA binds exactly one IP:port — do not put peer-node endpoints
        // into localSecondary (that would multi-home one process). Extra cluster
        // endpoints are claimed via ISPN lease / VIP takeover, not SCTP multi-home.
        var link = new Ss7Config.Link(
                linkName,
                local,
                cfg.peerIp() + ":" + cfg.peerPort(),
                java.util.List.of(),                     // localSecondary — never null (Ss7StackBuilder NPE)
                cfg.ipChannelType().toLowerCase(),       // "sctp" | "tcp"
                "client",                                // this RA always dials out
                null,                                    // server name — n/a for type=client
                null,                                    // aspId — sequential default
                null);                                   // heartbeat — default false (M3UA ASP BEAT, RFC 4666 §3.5.5)
        // DESIGN §10.2 P3 guard: SCTP protocol timers are intentionally NOT configurable
        // on this path. Keep the stack's RFC 4960 §15 defaults (RTO.Initial 3s,
        // Path.Max.Retrans 5, HB.interval 30s). Failover speed must come from SCTP
        // multi-homing + the M3UA ASP state machine, never from fast heartbeats or
        // aggressive RTO tuning (Nextgen STP RUNBOOK §D audit). connectDelay above is
        // management-level reconnect pacing only, not an RFC 4960 timer.
        var sctp = new Ss7Config.Sctp(1000, cfg.sctpWorkerThreads(), 256, 256, List.of(link));

        var as = new Ss7Config.As(
                "AS1",
                cfg.defaultTrafficMode(),
                cfg.ipspClient() ? "ipsp" : "as",
                cfg.ipspClient() ? "client" : null,
                "se",
                cfg.routingContext(),
                cfg.networkAppearance(),
                1,
                List.of(linkName));
        var route = new Ss7Config.Route(
                new Ss7Config.Dest(cfg.destinationPointCode(), cfg.originatingPointCode(), cfg.serviceIndicator()),
                "AS1");
        var m3ua = new Ss7Config.M3ua(0, cfg.deliveryMessageThreadCount(), List.of(as), List.of(route));

        var localPoint = new Ss7Config.LocalPoint(
                cfg.originatingPointCode(),
                networkIndicatorName(cfg.networkIndicator()),
                0,
                List.of(cfg.destinationPointCode()));
        // GT fields explicit (Ss7ConfigLoader.normAddr defaults): the loader fills them for JSON,
        // a programmatic Ss7Config is not normalised and Ss7StackBuilder refuses a GT without
        // type / plan (jSS7 9.2.11-j25).
        var wildcard = new Ss7Config.Addr(null, null, "*", "GT0100", "even", "isdn", "international", null);
        var toLocal = new Ss7Config.Addr(cfg.originatingPointCode(), null, null, null, null, null, null, null);
        var toRemote = new Ss7Config.Addr(cfg.destinationPointCode(), null, null, null, null, null, null, null);
        var ruleInbound = new Ss7Config.Rule("remote", 0, "K", wildcard, toLocal, null);
        var ruleOutbound = new Ss7Config.Rule("local", 0, "K", wildcard, toRemote, null);
        var sccp = new Ss7Config.Sccp(List.of(localPoint), List.of(ruleInbound, ruleOutbound));

        // dialogIdRangeStart/End: 0,0 → jSS7 defaults; otherwise partitioned OTID space (ADR 0001).
        cfg.validateDialogIdRange();
        var tcap = new Ss7Config.Tcap(
                cfg.dialogIdleTimeoutMs(), cfg.invokeTimeoutMs(), cfg.maxDialogs(),
                cfg.dialogIdRangeStart(), cfg.dialogIdRangeEnd(), false, false);

        String protocol = cfg.mapEnabled() ? "map" : (cfg.capEnabled() ? "cap" : "tcap");
        var service = new Ss7Config.Service("primary", cfg.localSsn(), protocol);

        return new Ss7Config(cfg.stackName(), protocols, sctp, m3ua, sccp, tcap, List.of(service));
    }

    /** MTP3 network indicator: 0=international, 1=spare, 2=national, 3=reserved. */
    private static String networkIndicatorName(int ni) {
        return switch (ni) {
            case 0 -> "international";
            case 1 -> "spare";
            case 3 -> "reserved";
            default -> "national";
        };
    }
}
