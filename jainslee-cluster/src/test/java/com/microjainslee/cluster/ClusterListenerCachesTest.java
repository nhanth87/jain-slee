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

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.util.ArrayList;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.microjainslee.core.MicroSleeConfiguration;

import org.infinispan.Cache;
import org.infinispan.commons.marshall.JavaSerializationMarshaller;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.manager.DefaultCacheManager;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryCreated;
import org.infinispan.notifications.cachelistener.event.CacheEntryCreatedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A clustered listener is installed on every member of the view. A member that never
 * defined the cache (the witness, an HTTP-only node) used to fail that installation
 * with ISPN000436, so the RA that registered it failed to activate.
 */
class ClusterListenerCachesTest {

    @TempDir
    Path tempDir;

    @Listener(clustered = true, observation = Listener.Observation.POST)
    public static final class Recorder {
        final List<String> keys = new CopyOnWriteArrayList<>();

        @CacheEntryCreated
        public void onCreated(CacheEntryCreatedEvent<String, String> e) {
            keys.add(e.getKey());
        }
    }

    /**
     * The lab order: ss7-1 registers its sticky-command listener, then ss7-2 and the
     * witness join; ss7-2 registers its own. Members without the cache templates failed
     * this with ISPN000436 whenever the witness was in the view at that moment (a test
     * asserting that Infinispan failure was dropped: it depends on the join timing and
     * guards nothing of ours); ClusterManager members must not fail it.
     */
    @Test
    void clusterManagerMembersRegisterListenersWhileAWitnessIsInTheView() throws Exception {
        List<DefaultCacheManager> members = new ArrayList<>();
        String cluster = "listener-cm-" + System.nanoTime();
        try {
            ClusterManager n1 = ClusterManager.adopt(bareMember(members, cluster, "cm-1"), "cm-1", true);
            Cache<String, String> c1 = n1.getCache(Ss7DialogCacheNames.RA_STICKY_COMMANDS, CacheMode.DIST_SYNC);
            Recorder recorder = new Recorder();
            c1.addListener(recorder);
            ClusterManager n2 = ClusterManager.adopt(bareMember(members, cluster, "cm-2"), "cm-2", true);
            ClusterManager witness = ClusterManager.adopt(bareMember(members, cluster, "cm-w"), "cm-w", true);
            awaitView(members, 3);
            // The witness only votes on leases; it never asks for the sticky-command cache.
            RaDialogLeaseCaches.createUnscheduled(witness, "ra-jss7", RaDialogLeaseCaches.DEFAULT_LEASE_TTL_MS);

            // Whenever Infinispan asks the witness to host the listener, it can: the witness
            // has a configuration for the cache although it never uses it. (Whether and when
            // Infinispan does ask is its own scheduling: in some runs the witness never starts
            // the cache, so this is the deterministic check of the fix.)
            assertThat(witness.getCacheManager().getCacheConfiguration(Ss7DialogCacheNames.RA_STICKY_COMMANDS))
                    .as("witness has a configuration for %s", Ss7DialogCacheNames.RA_STICKY_COMMANDS)
                    .isNotNull();
            Cache<String, String> c2 = n2.getCache(Ss7DialogCacheNames.RA_STICKY_COMMANDS, CacheMode.DIST_SYNC);
            c2.addListener(new Recorder());   // ISPN000436 from the witness before the fix

            awaitStableMembers(c2, 2);   // the two data members; the witness may or may not join
            for (int i = 0; i < 20; i++) {
                c2.put("envelope-" + i, "cmd");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (recorder.keys.size() < 20 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(recorder.keys).hasSize(20);
        } finally {
            stopAll(members);
        }
    }

    private DefaultCacheManager bareMember(List<DefaultCacheManager> members, String cluster, String nodeId)
            throws Exception {
        Path ping = tempDir.resolve(cluster);
        Files.createDirectories(ping);
        System.setProperty("jgroups.file_ping.dir", ping.toString());
        GlobalConfigurationBuilder global = GlobalConfigurationBuilder.defaultClusteredBuilder();
        global.transport().clusterName(cluster).nodeName(nodeId)
                .addProperty("configurationFile", "jgroups-tcp-file-ping.xml");
        global.cacheManagerName("listener-" + nodeId);
        var allow = global.serialization().marshaller(new JavaSerializationMarshaller()).allowList();
        for (String regexp : MarshallingAllowList.REGEXPS) {
            allow.addRegexp(regexp);
        }
        DefaultCacheManager manager = new DefaultCacheManager(global.build(), true);
        members.add(manager);
        return manager;
    }

    private static void awaitView(List<DefaultCacheManager> members, int size) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (members.stream().allMatch(m -> m.getMembers() != null && m.getMembers().size() == size)) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("view did not converge to " + size);
    }

    private static void stopAll(List<DefaultCacheManager> members) {
        for (int i = members.size() - 1; i >= 0; i--) {
            try {
                members.get(i).stop();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
        System.clearProperty("jgroups.file_ping.dir");
    }

    @Test
    void anOwnedClusterManagerResolvesEveryListenerCacheFromItsFirstConfiguration() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        String prevAddr = System.getProperty("jgroups.bind.address");
        String prevPort = System.getProperty("jgroups.tcp.port");
        System.setProperty("jgroups.bind.address", "127.0.0.1");
        System.setProperty("jgroups.tcp.port", Integer.toString(port));
        ClusterManager cm = new ClusterManager(MicroSleeConfiguration.builder()
                .clusterEnabled(true).nodeId("tpl-1").clusterStack("tcp")
                .clusterInitialHosts("127.0.0.1[" + port + "]").build(), "tpl-1");
        try {
            cm.start();
            // What a member that never uses the bus does when a clustered listener arrives:
            for (String name : List.of("ra-anything-event", "ra-jss7-sticky-cmd")) {
                Cache<Object, Object> c = cm.getCacheManager().getCache(name);
                assertThat(c.getCacheConfiguration().clustering().cacheMode()).as(name).isEqualTo(CacheMode.DIST_SYNC);
            }
            // What the bus itself does on a node: request its cache through ClusterManager.
            Cache<Object, Object> ingress = cm.getCache(ContainerStickyEventIngress.CACHE_NAME, CacheMode.DIST_SYNC);
            assertThat(ingress.getCacheConfiguration().clustering().cacheMode()).isEqualTo(CacheMode.DIST_SYNC);
        } finally {
            cm.stop();
            restore("jgroups.bind.address", prevAddr);
            restore("jgroups.tcp.port", prevPort);
        }
    }

    /** Every bus with a clustered listener is covered by a template; adding one without updating the list fails here. */
    @Test
    void everyListenerBusCacheNameIsCoveredByATemplate() {
        List<String> busCaches = List.of(
                ContainerStickyEventIngress.CACHE_NAME,
                RaStickyEventBus.cacheNameFor("ra-jss7"),
                RaStickyEventBus.cacheNameFor("http-server"),
                RaActivityCacheNames.stickyCommands("ra-jss7"),
                RaActivityCacheNames.stickyCommands("http-server"),
                Ss7DialogCacheNames.RA_STICKY_COMMANDS);
        for (String name : busCaches) {
            assertThat(ClusterListenerCaches.NAMES.stream().anyMatch(t -> glob(t).matcher(name).matches()))
                    .as(name).isTrue();
        }
    }

    private static void awaitStableMembers(Cache<?, ?> cache, int members) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            var topology = cache.getAdvancedCache().getDistributionManager().getCacheTopology();
            if (topology.getPhase() == org.infinispan.topology.CacheTopology.Phase.NO_REBALANCE
                    && topology.getActualMembers().size() >= members) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("cache topology not stable with at least " + members + " members: "
                + cache.getAdvancedCache().getDistributionManager().getCacheTopology());
    }

    private static Pattern glob(String template) {
        return Pattern.compile(Pattern.quote(template).replace("*", "\\E.*\\Q"));
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
