/*
 * micro-jainslee 1.2.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.cluster;

import com.microjainslee.core.MicroSleeConfiguration;

import org.infinispan.Cache;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachemanagerlistener.annotation.Merged;
import org.infinispan.notifications.cachemanagerlistener.annotation.ViewChanged;
import org.infinispan.notifications.cachemanagerlistener.event.ViewChangedEvent;
import org.jgroups.JChannel;
import org.jgroups.Message;
import org.jgroups.protocols.FD_ALL3;
import org.jgroups.stack.Protocol;
import org.jgroups.stack.ProtocolStack;
import org.jgroups.util.MessageBatch;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * One cluster member in its own JVM, driven by {@link FdLab} over stdin/stdout. It runs the
 * production {@link ClusterManager}; events carry the host's wall clock so the lab can
 * compare them with the moment it sent the signal.
 */
final class FdLabNode {

    private static final String RA = "fdlab";

    private final ClusterManager cm;
    private final RaDialogLeaseCaches leases;
    private final ArrivalGap arrivals = new ArrivalGap();
    private final AtomicLong loadMaxNanos = new AtomicLong();
    private final AtomicLong loadSent = new AtomicLong();
    private final AtomicLong loadFailed = new AtomicLong();
    private final AtomicLong probeMaxNanos = new AtomicLong();
    private volatile long[] probeNanos = new long[0];

    private FdLabNode(ClusterManager cm) {
        this.cm = cm;
        this.leases = RaDialogLeaseCaches.createUnscheduled(cm, RA, 600_000L);
    }

    public static void main(String[] args) throws Exception {
        String node = System.getProperty("lab.node");
        StallGuard.beatMs = Long.getLong("lab.beat", StallGuard.beatMs);
        ClusterManager cm = new ClusterManager(MicroSleeConfiguration.builder()
                .clusterEnabled(true)
                .clusterStack("tcp")
                .clusterInitialHosts(System.getProperty("lab.hosts"))
                .nodeId(node)
                .build(), node);
        cm.start();
        FdLabNode lab = new FdLabNode(cm);
        cm.getCacheManager().addListener(new Views());
        channel(cm).getProtocolStack().insertProtocol(lab.arrivals, ProtocolStack.Position.BELOW, FD_ALL3.class);
        event("UP members=" + cm.getCacheManager().getMembers().size());
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            lab.command(line.trim().split(" "));
        }
        Runtime.getRuntime().halt(0);              // stdin closed: the lab is gone
    }

    private void command(String[] c) {
        switch (c[0]) {
            case "hold" -> daemon("hold", () -> hold(c[1]));
            case "standby" -> daemon("standby", () -> standby(c[1]));
            case "probe" -> daemon("probe", this::probe);
            case "load" -> daemon("load", () -> load(Integer.parseInt(c[1]), Integer.parseInt(c[2])));
            case "latency" -> daemon("latency", () -> latency(Integer.parseInt(c[1])));
            case "reset" -> {
                arrivals.reset();
                loadMaxNanos.set(0);
                probeMaxNanos.set(0);
                event("RESET");
            }
            case "stats" -> stats();
            default -> event("UNKNOWN " + c[0]);
        }
    }

    /** Own a lease and watch the transmit fence, like the node that serves the dialog. */
    private void hold(String key) {
        event("HOLD " + key + " " + leases.tryClaim(key));
        boolean last = true;
        long previous = System.nanoTime();
        while (true) {
            pause(5);
            long now = System.nanoTime();
            if (now - previous > 300_000_000L) {
                event("GAP " + (now - previous) / 1_000_000);
            }
            previous = now;
            boolean may = leases.available() && leases.isLocalOwner(key);
            if (may != last) {
                event("FENCE " + key + " " + (may ? "open" : "closed"));
                last = may;
            }
        }
    }

    /** Take the lease over as soon as its owner has left the view. */
    private void standby(String key) {
        while (true) {
            RaDialogLease lease = leases.lookup(key);
            if (lease != null && cm.getNodeId().equals(lease.ownerNodeId())) {
                event("TAKEOVER " + key);
                return;
            }
            if (lease != null && !cm.isNodePresent(lease.ownerNodeId())) {
                try {
                    leases.takeOver(key);
                } catch (RuntimeException e) {
                    event("TAKEOVER-ERROR " + e.getClass().getSimpleName());
                }
            }
            pause(5);
        }
    }

    /** A synchronous writer on the fenced cache: how long is a caller held up? */
    private void probe() {
        long n = 0;
        while (true) {
            long start = System.nanoTime();
            String outcome = "ok";
            try {
                leases.tryClaim("probe-" + cm.getNodeId() + "-" + (n++ % 64));
            } catch (RuntimeException e) {
                outcome = e.getClass().getSimpleName();
            }
            long took = System.nanoTime() - start;
            probeMaxNanos.accumulateAndGet(took, Math::max);
            if (took > 250_000_000L || !"ok".equals(outcome)) {
                event("STALL " + took / 1_000_000 + " " + outcome);
            }
            try {
                leases.release("probe-" + cm.getNodeId() + "-" + ((n - 1) % 64));
            } catch (RuntimeException e) {
                event("RELEASE-ERROR " + e.getClass().getSimpleName());
            }
            pause(10);
        }
    }

    /** Asynchronous writers, as the write-behind lane issues them. */
    private void load(int perSecond, int bytes) {
        Cache<String, String> cache = cm.getCache("fdlab-load", CacheMode.REPL_SYNC);
        String value = "x".repeat(bytes);
        long start = System.nanoTime();
        long n = 0;
        while (true) {
            long due = start + n * 1_000_000_000L / perSecond;
            long wait = due - System.nanoTime();
            if (wait > 0) {
                LockSupport.parkNanos(wait);
            }
            long before = System.nanoTime();
            cache.putAsync(cm.getNodeId() + (n % 1000), value)
                    .whenComplete((v, e) -> (e == null ? loadSent : loadFailed).incrementAndGet());
            loadMaxNanos.accumulateAndGet(System.nanoTime() - before, Math::max);
            n++;
        }
    }

    /** Healthy-path cost of one synchronous replicated write. */
    private void latency(int count) {
        Cache<String, String> cache = cm.getCache("fdlab-latency", CacheMode.REPL_SYNC);
        String value = "x".repeat(400);
        for (int i = 0; i < count; i++) {
            cache.put("w" + cm.getNodeId() + (i % 100), value);
        }
        long[] took = new long[count];
        for (int i = 0; i < count; i++) {
            long t = System.nanoTime();
            cache.put("w" + cm.getNodeId() + (i % 100), value);
            took[i] = System.nanoTime() - t;
            pause(1);
        }
        Arrays.sort(took);
        probeNanos = took;
        event("LATENCY p50us=" + took[count / 2] / 1000 + " p99us=" + took[count * 99 / 100] / 1000
                + " maxus=" + took[count - 1] / 1000);
    }

    private void stats() {
        ProtocolStack stack = channel(cm).getProtocolStack();
        FD_ALL3 fd = stack.findProtocol(FD_ALL3.class);
        long senderThreads = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("sender to ") || t.getName().startsWith("peer-lane")).count();
        long cpuMs = ((com.sun.management.OperatingSystemMXBean)
                java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime() / 1_000_000;
        event("STATS suspects=" + fd.getSuspectEventsSent()
                + " maxGapMs=" + arrivals.maxGapMs()
                + " loadMaxMs=" + loadMaxNanos.get() / 1_000_000
                + " loadOk=" + loadSent.get() + " loadFailed=" + loadFailed.get()
                + " probeMaxMs=" + probeMaxNanos.get() / 1_000_000
                + arrivals.perPeer()
                + " senderThreads=" + senderThreads + " cpuMs=" + cpuMs);
    }

    static JChannel channel(ClusterManager cm) {
        var transport = org.infinispan.factories.GlobalComponentRegistry.componentOf(cm.getCacheManager(),
                org.infinispan.remoting.transport.Transport.class);
        return ((org.infinispan.remoting.transport.jgroups.JGroupsTransport) transport).getChannel();
    }

    private static void daemon(String name, Runnable body) {
        Thread t = new Thread(body, "fdlab-" + name);
        t.setDaemon(true);
        t.start();
    }

    private static void pause(long ms) {
        LockSupport.parkNanos(ms * 1_000_000L);
    }

    private static synchronized void event(String text) {
        System.out.println("EVT " + System.currentTimeMillis() + " " + text);
        System.out.flush();
    }

    @Listener
    public static final class Views {
        @ViewChanged
        @Merged
        public void onView(ViewChangedEvent e) {
            event("VIEW " + e.getNewMembers().size() + " "
                    + String.join(",", e.getNewMembers().stream().map(Object::toString).sorted().toList()));
        }
    }

    /** Longest silence per peer as FD_ALL3 sees it (any message counts, like in FD_ALL3). */
    static final class ArrivalGap extends Protocol {
        private final Map<Object, long[]> last = new ConcurrentHashMap<>();

        @Override
        public Object up(Message msg) {
            seen(msg.getSrc());
            return up_prot.up(msg);
        }

        @Override
        public void up(MessageBatch batch) {
            seen(batch.sender());
            up_prot.up(batch);
        }

        private void seen(Object src) {
            if (src == null) {
                return;
            }
            long now = System.nanoTime();
            long[] slot = last.computeIfAbsent(src, k -> new long[] {now, 0L});
            synchronized (slot) {
                slot[1] = Math.max(slot[1], now - slot[0]);
                slot[0] = now;
            }
        }

        void reset() {
            last.clear();
        }

        /** {@code  gap.<peer>=ms}, counting the silence that is still going on. */
        String perPeer() {
            StringBuilder out = new StringBuilder();
            long now = System.nanoTime();
            last.forEach((src, slot) -> {
                synchronized (slot) {
                    out.append(" gap.").append(src).append('=')
                            .append(Math.max(slot[1], now - slot[0]) / 1_000_000);
                }
            });
            return out.toString();
        }

        long maxGapMs() {
            long max = 0;
            for (long[] slot : last.values()) {
                synchronized (slot) {
                    max = Math.max(max, slot[1]);
                }
            }
            return max / 1_000_000;
        }
    }
}
