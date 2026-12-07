/*
 * micro-jainslee — example application (example-ss7-cluster-lab)
 */

package com.example.ss7clusterlab;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.core.EventDeliveryMode;
import com.microjainslee.core.EventMask;
import com.microjainslee.core.MicroSleeConfiguration;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.core.SbbTypePoolConfig;
import com.microjainslee.ra.jss7.Ss7RaEndpoint;
import com.microjainslee.ra.jss7.Ss7ResourceAdaptor;
import com.microjainslee.ra.jss7.event.Ss7MapEvent;
import com.microjainslee.ra.jss7.transport.StandbyLink;
import com.microjainslee.ra.jss7.transport.Ss7Stack;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.restcomm.protocols.ss7.config.Ss7Config;
import org.restcomm.protocols.ss7.config.Ss7ConfigLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One SS7 node of the active/active lab.
 *
 * <p>Boot order matters: the cluster joins first, so ra-jss7 starts in cluster mode
 * (OTID-range inbound router, dialog leases, SCTP endpoint coordinator); then the
 * container; then the SBB type and its event mapping; the RA last, because
 * {@code registerRa} activates it and traffic may arrive immediately.
 *
 * <p>System properties:
 * <ul>
 *   <li>{@code lab.node.id} — cluster node id ({@code ss7-1}, {@code ss7-2})</li>
 *   <li>{@code lab.cluster.hosts} — JGroups TCPPING hosts, e.g. {@code 127.0.0.1[7800],127.0.0.1[7801]}</li>
 *   <li>{@code lab.ss7.config} — this node's jSS7 {@link Ss7Config} JSON</li>
 *   <li>{@code lab.ss7.standby} — optional JSON listing other nodes' links this node may take over</li>
 *   <li>{@code jgroups.bind.address} / {@code jgroups.tcp.port} — this node's JGroups endpoint</li>
 * </ul>
 */
public final class ClusterLabNode {

    private static final Logger LOG = LogManager.getLogger(ClusterLabNode.class);
    private static final Logger STATS = LogManager.getLogger("lab.stats");

    private ClusterLabNode() {
    }

    public static void main(String[] args) {
        try {
            run();
        } catch (Throwable startupFailure) {
            // The stack's non-daemon threads would keep a node that never came up alive
            // forever (lab, 2026-12-04: a bench waited on it for hours): fail the process.
            LOG.error("ss7 lab node failed to start", startupFailure);
            LogManager.shutdown();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        String nodeId = required("lab.node.id");
        String hosts = required("lab.cluster.hosts");
        Ss7Config ss7Config = Ss7ConfigLoader.load(Path.of(required("lab.ss7.config")));
        String standbyFile = System.getProperty("lab.ss7.standby", "");
        List<StandbyLink> standby = standbyFile.isBlank() ? List.of() : loadStandbyLinks(Path.of(standbyFile));

        // lab.cluster=false: one node without clustering — the capacity baseline of the
        // same RA + SBB, to tell the cost of the cluster layer from the rest.
        boolean clustered = Boolean.parseBoolean(System.getProperty("lab.cluster", "true"));
        ClusterManager cluster = new ClusterManager(MicroSleeConfiguration.builder()
                .clusterEnabled(clustered)
                .clusterStack("tcp")
                .clusterInitialHosts(hosts)
                .nodeId(nodeId)
                .build(), nodeId);
        cluster.start();
        LOG.info("[{}] cluster {}: members={}", nodeId, clustered ? "joined" : "disabled", members(cluster));

        MicroSleeContainer container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .nodeId(nodeId)
                .preferVirtualThreads(true)
                .eventDeliveryMode(EventDeliveryMode.valueOf(System.getProperty("lab.event.delivery", "SYNC")))
                .sbbPoolMin(64)
                .sbbPoolMax(65_536)
                .build());
        container.start();

        LabStats stats = new LabStats();
        Ss7ResourceAdaptor ra = new Ss7ResourceAdaptor();
        ra.setSs7Config(ss7Config);
        ra.setStandbyLinks(standby);
        // Write-behind window of the dialog state. The default (100 ms) is longer than
        // this lab's whole dialog, so a short dialog is never replicated; 0 replicates
        // every dialog as soon as the lane gets to it.
        ra.setReplicationDelayMs(Long.getLong("lab.replication.delay.ms",
                Ss7ResourceAdaptor.DEFAULT_REPLICATION_DELAY_MS));
        // Refuse new dialogs (TCAP abort, resource limitation) while the node is behind,
        // instead of queueing them until the peer's timers fail them all.
        ra.setOverloadControl(Boolean.parseBoolean(System.getProperty("lab.overload.control", "true")));
        if (clustered) {
            ra.setClusterManager(cluster);
        }
        Ss7RaEndpoint ss7 = new Ss7RaEndpoint(ra);

        // JSLEE §8.6 event mask: the SBB handles MAP service messages only. Without it the
        // router hands it every event of the dialog (TC-BEGIN/CONTINUE/END and each MAP
        // dialog event), ~4.5 deliveries per USSD dialog instead of 2 — each one a
        // transaction and a virtual-thread handoff on the router's single worker.
        container.registerSbbType(UssdMenuSbb.class,
                SbbTypePoolConfig.builder(() -> new UssdMenuSbb(ss7, stats, nodeId))
                        .minIdle(64)
                        .maxActive(65_536)
                        .defaultEventMask(new EventMask(Ss7MapEvent.Service.class))
                        .build());
        container.mapEventToSbb(Ss7MapEvent.Service.class, "UssdMenuSbb");
        container.registerRa(ss7, ss7);
        CacheWriteCounter cacheWrites = new CacheWriteCounter();
        cacheWrites.attach(cluster.getCacheManager());
        if (!ra.isActive()) {
            throw new IllegalStateException("ra-jss7 did not activate");
        }
        LOG.info("[{}] ra-jss7 active: links={} standby={}", nodeId,
                ra.stack().ownEndpoints(), standby.stream().map(StandbyLink::endpoint).toList());

        ScheduledExecutorService reporter = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "lab-stats");
            t.setDaemon(true);
            return t;
        });
        long[] last = new long[5];
        double[] lastLatchSeconds = new double[1];
        var router = container.getEventRouter();
        reporter.scheduleAtFixedRate(() -> {
            cacheWrites.attach(cluster.getCacheManager());
            long begins = stats.begins.get();
            long done = stats.completed.get();
            // Router health: SBB deliveries per second, the mean time the router's single
            // worker waited for each, and how full its ring is.
            long delivered = router.getLatchAwaitCount();
            double latchSeconds = router.getLatchAwaitSecondsTotal();
            long deliveredNow = delivered - last[2];
            long meanWaitMicros = deliveredNow == 0 ? 0
                    : Math.round((latchSeconds - lastLatchSeconds[0]) * 1_000_000 / deliveredNow);
            STATS.info("[{}] tps={} begins/s={} completed={} failures={} members={} links={}"
                            + " | sbb-events/s={} wait/event={}us send={}us ring={}/{} missing={} masked={} ring-full-waits={} refused={} by-type={} replication={} cache-writes={}",
                    nodeId, done - last[1], begins - last[0], done, stats.failures.get(),
                    members(cluster), linkSummary(ra.stack()),
                    deliveredNow, meanWaitMicros, meanSendMicros(stats, last), router.getRingLagSlots(), router.getRingCapacity(),
                    router.getMissingEntityCount(), router.getSkippedMaskCount(), router.getRingFullWaitCount(),
                    ra.refusedDialogs(), stats.delivered, replication(ra), cacheWrites.snapshot());
            last[0] = begins;
            last[1] = done;
            last[2] = delivered;
            lastLatchSeconds[0] = latchSeconds;
        }, 1, 1, TimeUnit.SECONDS);

        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            reporter.shutdownNow();
            try {
                container.stop();
            } finally {
                cluster.stop();
                stopped.countDown();
            }
        }, "lab-shutdown"));
        stopped.await();
    }

    /** {@code name=UP|down} per SCTP association — the stack's truth, not the RA lifecycle. */
    private static String linkSummary(Ss7Stack stack) {
        if (stack == null) {
            return "[]";
        }
        List<String> out = new ArrayList<>();
        for (Map<String, Object> a : stack.associationDetails()) {
            boolean up = Boolean.TRUE.equals(a.get("up"));
            out.add(a.get("name") + "=" + (up ? "UP" : "down"));
        }
        return out.toString();
    }

    /**
     * Standby links file:
     * <pre>{ "standby": [ { "as": "AS1", "link": { …Ss7Config link… } } ] }</pre>
     */
    static List<StandbyLink> loadStandbyLinks(Path file) throws IOException {
        JsonMapper mapper = JsonMapper.builder()
                .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
                .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
        StandbyFile parsed = mapper.readValue(Files.readString(file), StandbyFile.class);
        List<StandbyLink> out = new ArrayList<>();
        if (parsed.standby() != null) {
            for (StandbyEntry e : parsed.standby()) {
                out.add(new StandbyLink(e.link(), e.as()));
            }
        }
        return List.copyOf(out);
    }

    record StandbyFile(List<StandbyEntry> standby) { }

    record StandbyEntry(String as, Ss7Config.Link link) { }

    /** The write-behind lane: dialogs written, removed, and ended before they were ever written. */
    private static String replication(Ss7ResourceAdaptor ra) {
        var lane = ra.replicationLane();
        return lane == null ? "off"
                : "{written=" + lane.writes() + ", removed=" + lane.removals() + ", never-written=" + lane.neverWritten()
                        + ", coalesced=" + lane.coalesced() + ", backlog=" + lane.backlog() + "}";
    }

    private static String required(String key) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("missing -D" + key);
        }
        return v;
    }

    /** Mean time per {@code sendCommand} since the previous report, microseconds. */
    private static long meanSendMicros(LabStats stats, long[] last) {
        long sends = stats.sends.sum();
        long nanos = stats.sendNanos.sum();
        long n = sends - last[3];
        long mean = n == 0 ? 0 : (nanos - last[4]) / n / 1_000;
        last[3] = sends;
        last[4] = nanos;
        return mean;
    }


    private static int members(ClusterManager cluster) {
        var members = cluster.getCacheManager().getMembers();
        return members == null ? 1 : members.size();
    }

}
