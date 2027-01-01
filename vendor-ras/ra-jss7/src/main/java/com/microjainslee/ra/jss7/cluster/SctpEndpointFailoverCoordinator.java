/*
 * micro-jainslee 1.2.0
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 */
package com.microjainslee.ra.jss7.cluster;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.cluster.SctpEndpointLease;
import com.microjainslee.cluster.Ss7DialogClusterCaches;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.infinispan.AdvancedCache;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachelistener.annotation.PartitionStatusChanged;
import org.infinispan.notifications.cachelistener.event.PartitionStatusChangedEvent;
import org.infinispan.notifications.cachemanagerlistener.annotation.ViewChanged;
import org.infinispan.notifications.cachemanagerlistener.event.ViewChangedEvent;
import org.infinispan.partitionhandling.AvailabilityMode;
import org.infinispan.remoting.transport.Address;
import org.infinispan.remoting.transport.jgroups.JGroupsAddress;
import org.infinispan.topology.CacheTopology;
import org.jgroups.util.UUID;

/**
 * Decides which node serves each SCTP endpoint (ADR 0007). The fenced lease cache grants
 * ownership by compare-and-swap; one executor thread owns all link state and reconciles
 * it on view changes, availability changes and a periodic tick (local reads only).
 *
 * <ul>
 *   <li>A node without quorum closes every endpoint after {@code debounceMs}, and so does
 *       a node that was frozen, until a majority confirms it.</li>
 *   <li>The endpoint of an absent owner is taken over at once when the owner's process is
 *       provably gone or released it, otherwise after {@code graceMs}: an owner that is
 *       only cut off has closed its links by then.</li>
 *   <li>A returning owner asks for its endpoint; the holder closes the link first and then
 *       moves the lease.</li>
 *   <li>A node that never saw another member claims nothing: it cannot tell a cold start
 *       from being cut off ({@code loneStart} overrides this).</li>
 * </ul>
 */
@Listener
public final class SctpEndpointFailoverCoordinator {
    private static final Logger LOG = LogManager.getLogger(SctpEndpointFailoverCoordinator.class);
    private static final long TICK_MS = 250;
    private static final long MAX_BACKOFF_MS = 4_000;
    private static final int PROBE_TIMEOUT_MS = 200;
    private static final int CONFIRM_TIMEOUT_MS = 1_000;

    /**
     * Grace that outlasts a cut-off owner: the time the two sides of a cut may notice it
     * apart, plus its debounce and two ticks.
     */
    public static long graceFor(com.microjainslee.cluster.ClusterTiming timing, long debounceMs) {
        return timing.detectionSkewMs() + debounceMs + 2 * TICK_MS;
    }

    private final String nodeId;
    private final String memberId;
    private final EmbeddedCacheManager manager;
    private final AdvancedCache<String, SctpEndpointLease> cache;
    private final SctpEndpointBinder binder;
    private final ScheduledExecutorService executor;
    private final Ss7DialogClusterCaches caches;
    private final ClusterManager cluster;
    private final boolean loneStart;
    private final Map<String, InetSocketAddress> memberAddresses = new HashMap<>();
    private final Map<String, CompletableFuture<Boolean>> probes = new HashMap<>();
    private boolean joined;
    private final long debounceNs;
    private final long graceNs;
    private final Map<String, Link> links = new LinkedHashMap<>();
    private final AtomicBoolean queued = new AtomicBoolean();
    private volatile boolean running;
    private ScheduledFuture<?> timer;
    private long unavailableSince;
    private long acquisitions;
    private long handbacks;
    private long releases;
    private long bindFailures;
    private long unconfirmed;
    private long releaseFailures;
    private long writeFailures;
    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of());

    private static final class Link {
        final boolean home;
        SctpEndpointLease seen;
        Long enabledGeneration;
        boolean needsClose;
        boolean fenced = true;
        CompletableFuture<Boolean> pending;
        CompletableFuture<Boolean> confirmation;
        SctpEndpointLease confirmationFor;
        long absentSince;
        long retryAt;
        long backoffMs = TICK_MS;

        Link(boolean home) { this.home = home; }
    }

    private record Topology(CacheTopology cache, List<Address> view) {
        boolean ready() { return cache.getPhase() == CacheTopology.Phase.NO_REBALANCE; }

        boolean hasMember(String id, String node) {
            return view.stream().anyMatch(a -> id == null ? node.equals(a.toString()) : id.equals(memberId(a)));
        }

        boolean hasVoter(String id) {
            return cache.getActualMembers().stream().anyMatch(a -> view.contains(a) && id.equals(memberId(a)));
        }
    }

    private record LinkStatus(String owner, Long generation, boolean fenced, boolean enabled) { }
    private record Snapshot(Map<String, LinkStatus> links, Map<String, Long> counters) { }

    public SctpEndpointFailoverCoordinator(Collection<String> endpoints, Collection<String> owned,
            Ss7DialogClusterCaches caches, ClusterManager cluster, SctpEndpointBinder binder,
            ScheduledExecutorService executor, long debounceMs, long graceMs, boolean loneStart) {
        Set<String> home = Set.copyOf(owned);
        if (home.isEmpty() || !endpoints.containsAll(home) || endpoints.size() != Set.copyOf(endpoints).size()) {
            throw new IllegalArgumentException("Expected unique endpoint keys including at least one own endpoint");
        }
        if (debounceMs < 0 || graceMs < debounceMs || graceMs - debounceMs < TICK_MS) {
            throw new IllegalArgumentException("SCTP takeover grace must exceed fence debounce by at least " + TICK_MS + " ms");
        }
        this.cache = caches.endpointLeaseCache().getAdvancedCache();
        this.caches = caches;
        this.cluster = cluster;
        this.loneStart = loneStart;
        this.manager = cluster.getCacheManager();
        this.nodeId = cluster.getNodeId();
        this.memberId = memberId(manager.getAddress());
        this.binder = binder;
        this.executor = executor;
        this.debounceNs = TimeUnit.MILLISECONDS.toNanos(debounceMs);
        this.graceNs = TimeUnit.MILLISECONDS.toNanos(graceMs);
        endpoints.forEach(ep -> links.put(ep, new Link(home.contains(ep))));
        publishStatus();
    }

    private static String memberId(Address address) {
        if (address instanceof JGroupsAddress jg && jg.getJGroupsAddress() instanceof UUID uuid) {
            return uuid.toStringLong();
        }
        throw new IllegalStateException("Endpoint fencing requires a JGroups UUID address");
    }

    public void start() {
        manager.addListener(this);
        try {
            cache.addListener(this);
            running = true;
            timer = executor.scheduleWithFixedDelay(this::reconcile, 0, TICK_MS, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            running = false;
            unregister();
            throw e;
        }
    }

    public void stop() {
        running = false;
        if (timer != null) {
            timer.cancel(false);
        }
        try {
            // Lifecycle caller waits for sockets, never the cluster or an SS7 callback.
            CompletableFuture.runAsync(this::closeLinks, executor).join();
        } finally {
            unregister();
        }
    }

    private void unregister() {
        try {
            cache.removeListener(this);
        } finally {
            manager.removeListener(this);
        }
    }

    @ViewChanged
    public void onViewChanged(ViewChangedEvent event) { schedule(); }

    @PartitionStatusChanged
    public void onAvailabilityChanged(PartitionStatusChangedEvent<?, ?> event) {
        if (!event.isPre()) {
            schedule();
        }
    }

    private void schedule() {
        if (running && queued.compareAndSet(false, true)) {
            try {
                executor.execute(() -> {
                    queued.set(false);
                    reconcile();
                });
            } catch (RejectedExecutionException ignored) {
                queued.set(false);
            }
        }
    }

    private Topology quorum() {
        if (cluster.isSelfSuspect() || !cache.getStatus().allowInvocations() || cache.getAvailability() != AvailabilityMode.AVAILABLE) {
            return null;
        }
        var view = manager.getMembers();
        var topology = cache.getDistributionManager().getCacheTopology();
        if (view == null || topology == null || !topology.getActualMembers().contains(manager.getAddress())) {
            return null;
        }
        if (topology.getActualMembers().stream().filter(view::contains).limit(2).count() >= 2) {
            joined = true;
        } else if (!joined && !loneStart) {
            return null;
        }
        // Alone after the others left in order: the cache stays AVAILABLE. After losing them
        // it is DEGRADED and we do not get here.
        return new Topology(topology, view);
    }

    private SctpEndpointLease read(String ep) {
        var entry = cache.getDataContainer().peek(ep);
        return entry == null ? null : entry.getValue();
    }

    private void reconcile() {
        if (!running) {
            return;
        }
        long now = System.nanoTime();
        Topology topology = quorum();
        if (topology == null) {
            if (unavailableSince == 0) {
                unavailableSince = now;
            }
            for (var e : links.entrySet()) {
                Link link = e.getValue();
                link.fenced = true;
                link.absentSince = 0;
                if (now - unavailableSince >= debounceNs) {
                    close(e.getKey(), link);
                }
            }
        } else {
            unavailableSince = 0;
            rememberAddresses(topology.view());
            for (var e : links.entrySet()) {
                try {
                    reconcile(e.getKey(), e.getValue(), topology, now);
                } catch (RuntimeException err) {
                    LOG.warn("SCTP endpoint reconcile failed for {}", e.getKey(), err);
                }
            }
        }
        publishStatus();
    }

    private void reconcile(String ep, Link link, Topology topology, long now) {
        if (!topology.ready() || !topology.equals(quorum())) {
            return;
        }
        SctpEndpointLease lease = read(ep);
        if (!topology.equals(quorum())) {
            return;
        }
        if (link.seen != null && (lease == null || lease.generation() < link.seen.generation())) {
            // Never resume from a missing or older replica after a merge.
            link.fenced = true;
            close(ep, link);
            return;
        }
        link.seen = lease;
        boolean mine = holds(lease);
        link.fenced = !mine;
        if (link.needsClose && (!mine || link.enabledGeneration == null
                || link.enabledGeneration != lease.generation()) && !close(ep, link)) {
            return;
        }
        if (link.pending != null) {
            if (!link.pending.isDone()) {
                return;
            }
            link.pending = null;
        }
        if (lease == null) {
            if (link.home) {
                var first = SctpEndpointLease.firstClaim(ep, nodeId, memberId, System.currentTimeMillis());
                write(link, () -> cache.putIfAbsentAsync(ep, first).thenApply(prior -> prior == null), first, null);
            }
        } else if (mine) {
            link.absentSince = 0;
            String returning = lease.returnMemberId();
            if (!link.home && returning != null && topology.hasVoter(returning)) {
                link.fenced = true;
                if (close(ep, link) && topology.equals(quorum())) {
                    transfer(ep, link, lease, lease.homeNodeId(), returning, "handback");
                }
            } else if (link.enabledGeneration == null && now - link.retryAt >= 0) {
                activate(ep, link, lease, topology);
            }
        } else if (lease.released() || !topology.hasMember(lease.ownerMemberId(), lease.ownerNodeId())) {
            if (link.absentSince == 0) {
                link.absentSince = now;
            }
            if ((lease.released() || processGone(lease.ownerMemberId()) || now - link.absentSince >= graceNs) && topology.equals(quorum())) {
                transfer(ep, link, lease, nodeId, memberId, "takeover");
            }
        } else {
            link.absentSince = 0;
            if (link.home && lease.homeNodeId().equals(nodeId) && !memberId.equals(lease.returnMemberId())) {
                replace(ep, link, lease, lease.requestReturn(memberId), null);
            }
        }
    }

    /**
     * Asked on every tick until the grace ends: a killed process can leave the view before
     * the kernel closed its last socket. Never probed on the executor, which must stay free
     * to release our own links in time when we are the ones cut off.
     */
    private boolean processGone(String member) {
        CompletableFuture<Boolean> probe = probes.get(member);
        if (probe != null && !probe.isDone()) {
            return false;
        }
        if (probe != null && probe.join()) {
            return true;
        }
        InetSocketAddress address = memberAddresses.get(member);
        if (address != null) {
            CompletableFuture<Boolean> next = CompletableFuture.supplyAsync(
                    () -> ClusterManager.refusesConnections(address, PROBE_TIMEOUT_MS), Thread::startVirtualThread);
            probes.put(member, next);
            next.thenAccept(gone -> {
                if (gone) {
                    schedule();
                }
            });
        }
        return false;
    }

    private void rememberAddresses(List<Address> view) {
        for (Address member : view) {
            String id = memberId(member);
            probes.remove(id);             // back in the view: an old answer says nothing
            if (!memberAddresses.containsKey(id)) {
                InetSocketAddress address = cluster.physicalAddress(member);
                if (address != null) {
                    memberAddresses.put(id, address);
                }
            }
        }
    }

    private boolean holds(SctpEndpointLease lease) {
        return lease != null && nodeId.equals(lease.ownerNodeId()) && memberId.equals(lease.ownerMemberId());
    }

    private void activate(String ep, Link link, SctpEndpointLease lease, Topology topology) {
        // Repeat the local read on the executor immediately before touching the socket.
        if (!running || !topology.equals(quorum()) || !lease.equals(read(ep)) || !topology.equals(quorum())) {
            return;
        }
        if (!confirmed(ep, link, lease)) {
            return;
        }
        link.needsClose = true;
        try {
            binder.activate(ep, lease.generation());
            link.enabledGeneration = lease.generation();
            link.backoffMs = TICK_MS;
            if (!running || quorum() == null || !lease.equals(read(ep))) {
                link.fenced = true;
                close(ep, link);
            }
        } catch (Exception e) {
            bindFailures++;
            link.retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(link.backoffMs);
            link.backoffMs = Math.min(MAX_BACKOFF_MS, link.backoffMs * 2);
            LOG.warn("SCTP endpoint activation failed for {} generation {}", ep, lease.generation(), e);
            close(ep, link);
        }
    }

    /** Opens a link only on a lease that a majority holds too; asked again for every attempt. */
    private boolean confirmed(String ep, Link link, SctpEndpointLease lease) {
        CompletableFuture<Boolean> asked = link.confirmation;
        if (asked == null || !lease.equals(link.confirmationFor)) {
            link.confirmationFor = lease;
            link.confirmation = caches.confirmEndpointLease(lease, CONFIRM_TIMEOUT_MS);
            if (!link.confirmation.isDone()) {
                link.confirmation.whenComplete((ok, error) -> schedule());
                return false;
            }
            asked = link.confirmation;
        }
        if (!asked.isDone()) {
            return false;
        }
        link.confirmation = null;
        if (asked.isCompletedExceptionally() || !asked.join()) {
            unconfirmed++;
            link.retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TICK_MS);
            LOG.warn("SCTP endpoint {} stays closed: no majority confirms our lease generation {}", ep, lease.generation());
            return false;
        }
        return true;
    }

    private boolean close(String ep, Link link) {
        if (link.needsClose) {
            try {
                binder.deactivate(ep);
                link.needsClose = false;
                link.enabledGeneration = null;
                releases++;
            } catch (Exception e) {
                releaseFailures++;
                LOG.warn("SCTP endpoint release failed for {}", ep, e);
                return false;
            }
        }
        return true;
    }

    private void closeLinks() {
        Topology topology = quorum();
        for (var e : links.entrySet()) {
            String ep = e.getKey();
            Link link = e.getValue();
            link.fenced = true;
            if (close(ep, link) && topology != null && topology.ready() && topology.equals(quorum())) {
                SctpEndpointLease lease = read(ep);
                if (holds(lease)) {
                    transfer(ep, link, lease, nodeId, "", null);
                } else if (lease != null && memberId.equals(lease.returnMemberId())) {
                    replace(ep, link, lease, lease.requestReturn(null), null);
                }
            }
        }
        publishStatus();
    }

    private void transfer(String ep, Link link, SctpEndpointLease from, String node, String member, String action) {
        replace(ep, link, from, from.transferTo(node, member, System.currentTimeMillis()), action);
    }

    private void replace(String ep, Link link, SctpEndpointLease from, SctpEndpointLease to, String action) {
        write(link, () -> cache.replaceAsync(ep, from, to), to, action);
    }

    private void write(Link link, Supplier<CompletableFuture<Boolean>> op, SctpEndpointLease next, String action) {
        try {
            link.pending = op.get();
            link.pending.whenComplete((ok, error) -> {
                try {
                    executor.execute(() -> {
                        if (error != null) {
                            writeFailures++;
                            LOG.debug("SCTP endpoint lease write deferred for {}", next.endpointKey(), error);
                        } else if (Boolean.TRUE.equals(ok)) {
                            if (action != null && action.equals("handback")) {
                                handbacks++;
                            } else if (holds(next)) {
                                acquisitions++;
                            }
                            schedule();
                        }
                    });
                } catch (RejectedExecutionException ignored) {
                    // Stopping the RA.
                }
            });
        } catch (RuntimeException e) {
            writeFailures++;
            LOG.debug("SCTP endpoint lease write deferred for {}", next.endpointKey(), e);
        }
    }

    private void publishStatus() {
        Map<String, LinkStatus> state = new LinkedHashMap<>();
        links.forEach((ep, link) -> state.put(ep, new LinkStatus(
                link.seen == null || link.seen.released() ? null : link.seen.ownerNodeId(),
                link.seen == null ? null : link.seen.generation(), link.fenced, link.enabledGeneration != null)));
        snapshot = new Snapshot(Map.copyOf(state), Map.of("acquisitions", acquisitions, "handbacks", handbacks,
                "releases", releases, "bindFailures", bindFailures, "unconfirmed", unconfirmed, "releaseFailures", releaseFailures,
                "writeFailures", writeFailures));
    }

    public Map<String, Object> status() {
        Snapshot current = snapshot;
        Map<String, Object> states = new LinkedHashMap<>();
        current.links().forEach((ep, link) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("owner", link.owner());
            row.put("generation", link.generation());
            row.put("fenced", link.fenced());
            row.put("enabled", link.enabled());
            row.put("serving", binder.isServing(ep));
            states.put(ep, row);
        });
        return Map.of("endpoints", states, "counters", current.counters());
    }
}
