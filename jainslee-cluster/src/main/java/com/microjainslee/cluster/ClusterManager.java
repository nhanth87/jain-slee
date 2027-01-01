/*
 * micro-jainslee 1.1.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.cluster;

import com.microjainslee.core.MicroSleeConfiguration;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.infinispan.Cache;
import org.infinispan.commons.marshall.JavaSerializationMarshaller;
import org.infinispan.lifecycle.ComponentStatus;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.Configuration;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.global.GlobalConfiguration;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.factories.GlobalComponentRegistry;
import org.infinispan.manager.DefaultCacheManager;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.remoting.transport.Address;
import org.infinispan.remoting.transport.Transport;
import org.infinispan.remoting.transport.jgroups.JGroupsAddress;
import org.infinispan.remoting.transport.jgroups.JGroupsTransport;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * Production P2.1 — manages an Infinispan {@link EmbeddedCacheManager}
 * optionally wired to a JGroups transport.
 *
 * <p>The class encapsulates two deployment shapes:
 * <ul>
 *   <li><b>Local mode</b> (default, R&amp;D):
 *       {@link MicroSleeConfiguration#isClusterEnabled()} returns {@code false}.
 *       The Infinispan global config is built with {@code nonClusteredDefault()}
 *       so no JGroups transport is started and the cache manager behaves as a
 *       pure in-process {@link DefaultCacheManager}. This is the path used by
 *       all existing micro-jainslee unit tests, the embedded j25 example, and
 *       the Quarkus adapter when no cluster profile is active.</li>
 *   <li><b>Cluster mode</b>:
 *       {@code clusterEnabled = true}. A JGroups transport is configured with
 *       the {@code configurationFile} property pointing at
 *       {@code jgroups-tcp.xml} (or {@code jgroups-udp.xml}) and the
 *       {@code initial_hosts} property. The default transport is
 *       {@code defaultTransport()} so the embedder does not have to wire one
 *       in by hand. A node name is taken from
 *       {@link MicroSleeConfiguration#getNodeId()} or a fresh short UUID.</li>
 * </ul>
 *
 * <h2>Design constraints</h2>
 * <ul>
 *   <li>The class lives in a dedicated module so {@code jainslee-core} keeps a
 *       <b>clean compile-time boundary</b> with the cluster layer. The kernel
 *       never imports this class directly &mdash; integration happens
 *       reflectively (see
 *       {@code com.microjainslee.core.MicroSleeContainer#bindCluster(Object)}).</li>
 *   <li>Both modes share the same {@link #getCache(String, CacheMode)} entry
 *       point, so embedders (P2.2 ClusteredActivityContextNamingFacility,
 *       P2.3 DistributedSbbEntityPool, P2.4 ClusterEventRouter) can write
 *       cluster-agnostic code.</li>
 *   <li>No JGroups channel is started until {@link #start()} is called. That
 *       lets callers construct + register caches eagerly and defer the
 *       network join to a deterministic point in the lifecycle.</li>
 * </ul>
 */
public class ClusterManager {

    private static final Logger LOG = LogManager.getLogger(ClusterManager.class);

    /**
     * JGroups stack files. Infinispan ships its own pre-tuned stacks at
     * {@code default-configs/default-jgroups-tcp.xml} (TCP) and
     * {@code default-configs/default-jgroups-udp.xml} (UDP). Embedders
     * may override these by setting the {@code configurationFile}
     * JGroups property explicitly through the {@code properties} map
     * of a future advanced configuration; for the default
     * {@link MicroSleeConfiguration#getClusterStack()} values we use
     * the Infinispan-shipped files because they are tuned for
     * Infinispan's marshalling layer.
     */
    private static final String DEFAULT_TCP_STACK = "default-configs/default-jgroups-tcp.xml";
    private static final String DEFAULT_UDP_STACK = "default-configs/default-jgroups-udp.xml";
    /**
     * TCP stack with {@code TCPPING} (static host list) instead of
     * {@code MPING} (multicast). Multicast is routinely blocked on
     * containers/VMs/cloud NICs, and the Infinispan-shipped TCP stack has
     * no {@code TCPPING}, so {@link MicroSleeConfiguration#getClusterInitialHosts()}
     * was otherwise a no-op. See {@code jgroups-tcp-ping.xml} in this module.
     */
    private static final String TCP_PING_STACK = "com/microjainslee/cluster/jgroups-tcp-ping.xml";
    private static final String TCP_PING_INITIAL_HOSTS_TOKEN = "${jgroups.tcpping.initial_hosts:127.0.0.1[7800]}";

    /**
     * Java-serialization allow-list — see {@link MarshallingAllowList}.
     * Infinispan 15 defaults to ProtoStream; cluster + ms modules store plain
     * {@link java.io.Serializable} values and expect JDK serialization on the wire.
     */
    private final MicroSleeConfiguration configuration;
    private final String nodeId;
    private final boolean clusterMode;
    private final EmbeddedCacheManager cacheManager;
    private final boolean ownsCacheManager;
    private final ClusterTiming timing = ClusterTiming.fromSystemProperties();
    private final StallGuard stallGuard;
    private final ConcurrentMap<String, Cache<?, ?>> declaredCaches = new ConcurrentHashMap<>();

    /**
     * Build a {@code ClusterManager} from a {@link MicroSleeConfiguration}.
     * The {@code nodeIdOverride} argument wins over the configuration value
     * when non-null; this mirrors the JTA reflection pattern where the
     * container may pass a derived id (e.g. a Kubernetes pod name).
     *
     * <p>The constructor is idempotent on cache manager creation &mdash; it
     * <em>does not</em> start the JGroups transport (in cluster mode). Call
     * {@link #start()} to bring the transport up.
     *
     * @param configuration  the kernel configuration (must be non-null)
     * @param nodeIdOverride explicit node id override, or {@code null} to
     *                       fall back to {@code configuration.getNodeId()}
     *                       and finally to a fresh short UUID
     */
    public ClusterManager(MicroSleeConfiguration configuration, String nodeIdOverride) {
        this.configuration = Objects.requireNonNull(configuration,
                "MicroSleeConfiguration is required");
        this.clusterMode = configuration.isClusterEnabled();
        this.nodeId = resolveNodeId(configuration, nodeIdOverride);
        this.cacheManager = new DefaultCacheManager(initialConfiguration(), true);
        this.ownsCacheManager = true;
        this.stallGuard = stallGuard();
        LOG.info("ClusterManager created: nodeId={} clusterMode={} stack={} initialHosts={}",
                nodeId, clusterMode, configuration.getClusterStack(),
                configuration.getClusterInitialHosts());
    }

    /**
     * Share an existing {@link EmbeddedCacheManager} (one JGroups view).
     * {@link #stop()} does <em>not</em> stop the adopted manager — the owner does.
     */
    public static ClusterManager adopt(EmbeddedCacheManager manager, String nodeId, boolean clusterMode) {
        return new ClusterManager(manager, nodeId, clusterMode);
    }

    private ClusterManager(EmbeddedCacheManager manager, String nodeId, boolean clusterMode) {
        this.configuration = null;
        this.cacheManager = Objects.requireNonNull(manager, "cacheManager");
        this.nodeId = (nodeId == null || nodeId.isBlank())
                ? "node-" + UUID.randomUUID().toString().substring(0, 8)
                : nodeId;
        this.clusterMode = clusterMode;
        this.ownsCacheManager = false;
        this.stallGuard = stallGuard();
        // Only a manager with a transport can host clustered caches (ISPN000343).
        if (clusterMode && manager.getCacheManagerConfiguration().isClustered()) {
            ClusterListenerCaches.defineTemplates(manager);
            FencedCaches.define(manager, timing);
        }
        LOG.info("ClusterManager adopted existing manager: nodeId={} clusterMode={}",
                this.nodeId, clusterMode);
    }

    private static String resolveNodeId(MicroSleeConfiguration cfg, String override) {
        if (override != null && !override.isBlank()) {
            return override;
        }
        String cfgNode = cfg.getNodeId();
        if (cfgNode != null && !cfgNode.isBlank()) {
            return cfgNode;
        }
        // Short UUID keeps JGroups log lines readable; full 36-char UUIDs are
        // overwhelming when there are dozens of nodes in the view.
        return "node-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Load the bundled {@code TCPPING} stack and substitute the configured
     * {@code initial_hosts}, so {@code clusterInitialHosts()} actually drives
     * discovery on TCP (no multicast). Returns the XML text ready to hand to
     * Infinispan via {@code configurationXml}.
     */
    private static String loadTcpPingStack(String initialHosts) {
        String xml = loadStack(TCP_PING_STACK);
        if (!xml.contains(TCP_PING_INITIAL_HOSTS_TOKEN)) {
            throw new IllegalStateException("JGroups TCPPING stack missing initial_hosts token: "
                    + TCP_PING_INITIAL_HOSTS_TOKEN);
        }
        return xml.replace(TCP_PING_INITIAL_HOSTS_TOKEN, initialHosts.trim());
    }

    private static String loadStack(String resource) {
        try (InputStream in = ClusterManager.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing JGroups stack resource: " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read JGroups stack: " + resource, e);
        }
    }

    /** The JGroups stack this configuration runs on, with the {@link ClusterTiming} applied. */
    static String stackXml(String stack, String initialHosts, ClusterTiming timing) {
        boolean tcp = "tcp".equalsIgnoreCase(stack);
        return timing.applyTo(tcp && !isBlank(initialHosts) ? loadTcpPingStack(initialHosts)
                : loadStack(tcp ? DEFAULT_TCP_STACK : DEFAULT_UDP_STACK));
    }

    /**
     * Global configuration plus, in cluster mode, the {@link ClusterListenerCaches}
     * templates — defined before the manager joins a view, so a clustered listener
     * registered by any other member always finds its cache here.
     */
    private org.infinispan.configuration.parsing.ConfigurationBuilderHolder initialConfiguration() {
        var holder = new org.infinispan.configuration.parsing.ConfigurationBuilderHolder();
        holder.getGlobalConfigurationBuilder().read(buildGlobalConfiguration());
        if (clusterMode) {
            ClusterListenerCaches.defineTemplates(holder);
            FencedCaches.define(holder, timing);
        }
        return holder;
    }

    private GlobalConfiguration buildGlobalConfiguration() {
        GlobalConfigurationBuilder global = new GlobalConfigurationBuilder();
        // Always set a node name &mdash; Infinispan requires it even in local
        // mode (it becomes the cache manager JMX name).
        global.transport().nodeName(nodeId);
        global.cacheManagerName("micro-jainslee-" + nodeId);
        if (clusterMode) {
            // Inlined XML rather than a configurationFile: it carries clusterInitialHosts()
            // (TCPPING; multicast is unreliable on containers/VMs) and the ClusterTiming.
            global.transport()
                    .defaultTransport()
                    .addProperty("configurationXml", stackXml(configuration.getClusterStack(),
                            configuration.getClusterInitialHosts(), timing));
            // The JGroups thread pool is shared with the Infinispan
            // remote-command executor; named so it shows up clearly in
            // thread dumps.
            global.transport().transportThreadPool().name("jgroups-tp");
        } else {
            // No transport &mdash; explicit nonClusteredDefault so the global
            // config does not even allocate a JGroups executor.
            global.nonClusteredDefault();
            // Restore node name / manager name — nonClusteredDefault resets
            // transport defaults.
            global.transport().nodeName(nodeId);
            global.cacheManagerName("micro-jainslee-" + nodeId);
        }
        // Apply AFTER transport defaults. Infinispan 15 defaults to ProtoStream;
        // MS/cluster payloads are plain Serializable and must use JDK marshalling
        // or state transfer fails with "No marshaller registered for …ServiceStateRecord".
        var allow = global.serialization()
                .marshaller(new JavaSerializationMarshaller())
                .allowList();
        for (String regexp : MarshallingAllowList.REGEXPS) {
            allow.addRegexp(regexp);
        }
        return global.build();
    }

    /**
     * Start the JGroups transport if cluster mode is enabled. In local mode
     * this is a no-op (the Infinispan cache manager is already usable).
     *
     * <p>The method is idempotent; calling it twice on the same instance has
     * no effect.
     */
    public void start() {
        if (!clusterMode) {
            LOG.debug("ClusterManager.start(): local mode, no transport to start");
            return;
        }
        if (cacheManager.getStatus().isTerminated()) {
            throw new IllegalStateException("Cache manager already stopped; cannot start");
        }
        if (cacheManager.getStatus() != ComponentStatus.RUNNING) {
            cacheManager.start();
        }
        // In cluster mode, the JGroups channel is started lazily by
        // EmbeddedCacheManager.start() above. Surface the transport so the
        // embedder can see the local member id in the logs.
        LOG.info("ClusterManager started in cluster mode: nodeId={}", nodeId);
    }

    /**
     * Define and obtain a cache with the requested {@link CacheMode}. Calling
     * the method twice with the same {@code name} returns the <em>same</em>
     * cache instance (idempotent &mdash; matches Infinispan semantics).
     *
     * @param name non-null cache name
     * @param mode desired clustering mode; pass {@link CacheMode#LOCAL} to
     *             keep the cache node-local even in cluster mode (useful for
     *             transient state)
     * @param <K>  key type
     * @param <V>  value type
     * @return a started, ready-to-use Infinispan cache
     */
    public <K, V> Cache<K, V> getCache(String name, CacheMode mode) {
        return getCache(name, mode, false);
    }

    /**
     * ADR 0007 R3 — like {@link #getCache(String, CacheMode)} but, when
     * {@code awaitInitialTransfer} is {@code true}, the first call on a joining
     * node blocks until the cache holds the cluster's current contents.
     *
     * <p>
     * Use it for caches whose <b>absence</b> of an entry is a decision: OTID
     * ranges (an empty cache hides an overlap), dialog leases (an empty cache
     * looks like "nobody owns it"). Without it a node that just joined answers
     * from an empty replica.
     *
     * @param awaitInitialTransfer block the first access until state transfer ends
     */
    public <K, V> Cache<K, V> getCache(String name, CacheMode mode, boolean awaitInitialTransfer) {
        return defineCache(name, mode, awaitInitialTransfer, null);
    }

    /**
     * ADR 0007 D12 — a cache whose contents are a <b>fence</b>: dialog leases,
     * OTID ranges. Three properties together:
     * <ul>
     *   <li>the first access on a joining node waits for state transfer, so an
     *       empty replica is never mistaken for "nobody owns it";</li>
     *   <li>{@code whenSplit = DENY_READ_WRITES}: on a partition, the side without
     *       a majority of this cache's members gets {@code AvailabilityException}
     *       on every read and write — it cannot believe its stale copy, so it
     *       stops transmitting. With two SS7 nodes this needs a third member
     *       (the witness, {@link ClusterWitness}) that also defines the cache;</li>
     *   <li>{@code mergePolicy} decides conflicting entries when the partition
     *       heals.</li>
     * </ul>
     * In local (non-cluster) mode the partition settings are ignored.
     *
     * @param mergePolicy conflict resolution on merge, e.g. {@link RaDialogLeaseMergePolicy}
     */
    public <K, V> Cache<K, V> getFencedCache(String name, CacheMode mode,
            org.infinispan.conflict.EntryMergePolicy<K, V> mergePolicy) {
        return defineCache(name, mode, true, Objects.requireNonNull(mergePolicy, "mergePolicy"));
    }

    static ConfigurationBuilder clustered(CacheMode mode, boolean awaitInitialTransfer,
            org.infinispan.conflict.EntryMergePolicy<?, ?> mergePolicy, ClusterTiming timing) {
        ConfigurationBuilder builder = new ConfigurationBuilder();
        builder.clustering().cacheMode(mode)
                .remoteTimeout(timing.remoteTimeoutMs(), TimeUnit.MILLISECONDS)
                .stateTransfer().awaitInitialTransfer(awaitInitialTransfer);
        if (mergePolicy != null) {
            builder.clustering().partitionHandling()
                    .whenSplit(org.infinispan.partitionhandling.PartitionHandling.DENY_READ_WRITES)
                    .mergePolicy(mergePolicy);
        }
        return builder;
    }

    private <K, V> Cache<K, V> defineCache(String name, CacheMode mode, boolean awaitInitialTransfer,
            org.infinispan.conflict.EntryMergePolicy<K, V> mergePolicy) {
        Objects.requireNonNull(name, "cache name is required");
        Objects.requireNonNull(mode, "cache mode is required");
        @SuppressWarnings("unchecked")
        Cache<K, V> cached = (Cache<K, V>) declaredCaches.get(name);
        if (cached != null) {
            return cached;
        }
        Configuration configuration = clusterMode && mode.isClustered()
                ? clustered(mode, awaitInitialTransfer, mergePolicy, timing).build()
                : new ConfigurationBuilder().clustering().cacheMode(mode).build();
        Configuration predefined = cacheManager.getCacheConfiguration(name);
        if (predefined != null && !predefined.isTemplate()) {
            // Defined at start by ClusterListenerCaches (Infinispan refuses a second
            // definition, ISPN000453). It must be the configuration this caller asks for.
            if (predefined.clustering().cacheMode() != configuration.clustering().cacheMode()) {
                throw new IllegalStateException("cache " + name + " is predefined as "
                        + predefined.clustering().cacheMode() + ", requested "
                        + configuration.clustering().cacheMode());
            }
        } else {
            cacheManager.defineConfiguration(name, configuration);
        }
        Cache<K, V> cache = cacheManager.getCache(name);
        if (mergePolicy != null && configuration.clustering().cacheMode().isClustered()) {
            FencedCaches.repairEveryMerge(cache);
        }
        declaredCaches.put(name, cache);
        return cache;
    }

    /**
     * Convenience overload for cluster-agnostic code: defines a cache with
     * {@link CacheMode#LOCAL}. Returns a {@code <String,String>} cache, which
     * is enough for P2.2 ClusteredActivityContextNamingFacility when
     * {@code clusterEnabled = false} (R&amp;D mode).
     */
    public Cache<String, String> getLocalStringCache(String name) {
        return getCache(name, CacheMode.LOCAL);
    }

    /** @return the local node id (effective value, including auto-generated). */
    private StallGuard stallGuard() {
        // Half the failure-detection timeout: always before the others can exclude us.
        return clusterMode ? new StallGuard(cacheManager, nodeId, timing.fdTimeoutMs() / 2) : null;
    }

    /**
     * {@code true} from the moment this process runs again after being frozen until a
     * majority confirmed that it is still a member. Whatever it believes it owns may
     * belong to another node by then. Cheap enough to be asked per transmit.
     */
    public boolean isSelfSuspect() {
        return stallGuard != null && stallGuard.suspect();
    }

    /** How often this process was found to have been frozen. */
    public long stalls() {
        return stallGuard == null ? 0 : stallGuard.stalls();
    }

    StallGuard stallGuardForTest() {
        return stallGuard;
    }

    /**
     * Where a member of the current view listens, or {@code null} when unknown. Remember it
     * while the member is present: {@link #refusesConnections} can then tell a dead
     * process from a member that is only out of reach.
     */
    public InetSocketAddress physicalAddress(Address member) {
        var transport = GlobalComponentRegistry.componentOf(cacheManager, Transport.class);
        if (!(transport instanceof JGroupsTransport jgroups) || !(member instanceof JGroupsAddress address)
                || jgroups.getChannel() == null) {
            return null;
        }
        Object physical = jgroups.getChannel().down(
                new org.jgroups.Event(org.jgroups.Event.GET_PHYSICAL_ADDRESS, address.getJGroupsAddress()));
        return physical instanceof org.jgroups.stack.IpAddress ip
                ? new InetSocketAddress(ip.getIpAddress(), ip.getPort()) : null;
    }

    /** The JGroups channel is connected to the cluster, whatever its current view is. */
    public boolean isChannelConnected() {
        return GlobalComponentRegistry.componentOf(cacheManager, Transport.class) instanceof JGroupsTransport jgroups
                && jgroups.getChannel() != null && jgroups.getChannel().isConnected();
    }

    /**
     * The host answers and nothing listens on the port: that process is gone. Silence and
     * an accepted connection both mean "may still be running". Blocks up to {@code timeoutMs}.
     */
    public static boolean refusesConnections(InetSocketAddress address, int timeoutMs) {
        if (address == null) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(address, timeoutMs);
            return false;
        } catch (ConnectException e) {
            return String.valueOf(e.getMessage()).contains("refused");
        } catch (IOException e) {
            return false;
        }
    }

    public ClusterTiming timing() {
        return timing;
    }

    public String getNodeId() {
        return nodeId;
    }

    /**
     * Whether {@code candidateNodeId} is the local node or present in the
     * current Infinispan/JGroups membership view. Used by MS readiness to
     * treat {@code READY} published by a departed peer as unavailable.
     */
    public boolean isNodePresent(String candidateNodeId) {
        if (candidateNodeId == null || candidateNodeId.isBlank()) {
            return false;
        }
        if (candidateNodeId.equals(nodeId)) {
            return true;
        }
        if (!clusterMode) {
            return false;
        }
        var members = cacheManager.getMembers();
        if (members == null || members.isEmpty()) {
            return false;
        }
        for (var member : members) {
            // The transport nodeName is the JGroups logical name, which is what
            // Address.toString() returns. Exact match only: a substring match
            // reported "ss7-1" present while only "ss7-10" was, which would keep
            // a dead node's dialogs from ever being reclaimed.
            if (candidateNodeId.equals(String.valueOf(member))) {
                return true;
            }
        }
        return false;
    }

    /** @return {@code true} when a JGroups transport will be started. */
    public boolean isClusterMode() {
        return clusterMode;
    }

    /**
     * Alias for {@link #isClusterMode()} kept for callers that prefer the
     * Infinispan convention {@code isClustered()}. Both predicates are
     * equivalent; the cluster module always reports the same value through
     * either name.
     */
    public boolean isClustered() {
        return clusterMode;
    }

    /**
     * @return the underlying Infinispan {@link EmbeddedCacheManager}. Use
     *         sparingly &mdash; prefer {@link #getCache(String, CacheMode)}.
     *         Exposed for advanced integration tests.
     */
    public EmbeddedCacheManager getCacheManager() {
        return cacheManager;
    }

    /**
     * Stop the JGroups transport and release all cache resources. Safe to
     * call from {@code finally} blocks; idempotent.
     */
    public void stop() {
        if (stallGuard != null) {
            stallGuard.close();
        }
        try {
            if (ownsCacheManager && cacheManager.getStatus() == ComponentStatus.RUNNING) {
                cacheManager.stop();
            }
        } catch (RuntimeException re) {
            // Best-effort shutdown. Embedders usually call this from a
            // shutdown hook; surfacing an exception would mask whatever
            // actually caused the JVM to terminate. Log and move on.
            LOG.warn("Cache manager stop failed: {}", re.getMessage());
        } finally {
            declaredCaches.clear();
        }
        LOG.info("ClusterManager stopped: nodeId={} adopted={}", nodeId, !ownsCacheManager);
    }
}
