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

import java.util.List;

import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.Configuration;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.parsing.ConfigurationBuilderHolder;
import org.infinispan.manager.EmbeddedCacheManager;

/**
 * Caches that carry a <b>clustered</b> Infinispan listener, as templates every member
 * defines.
 *
 * <p>Infinispan installs a {@code @Listener(clustered = true)} on <em>every</em> member
 * of the cluster, not only on the members of that cache: each one runs
 * {@code cacheManager.getCache(name)}, and a member that has no configuration for the
 * name fails the registration ({@code ISPN000436 … no matching cache configuration
 * exists}). With a witness (ADR 0007 D12, cluster module only) or an HTTP-only node in
 * the view, the first RA to start its sticky bus after that member joined failed to
 * activate.
 *
 * <p>So every {@link ClusterManager} in cluster mode defines them from its very first
 * configuration, before it joins a view: wildcard names as templates (Infinispan resolves
 * {@code getCache("ra-x-event")} through {@code ra-*-event}), exact names as plain
 * configurations (a template name itself cannot be started). A member that
 * never uses a bus still hosts it on request; the template is the same configuration
 * the bus itself requests ({@code DIST_SYNC}, no wait for initial state), so the
 * members always agree.
 *
 * <p>A bus that adds a clustered listener on a new cache name must add that name here;
 * {@code ClusterListenerCachesTest} checks the existing buses against this list.
 */
public final class ClusterListenerCaches {

    /** {@link ContainerStickyEventIngress#CACHE_NAME}. */
    public static final String CONTAINER_EVENT_INGRESS = ContainerStickyEventIngress.CACHE_NAME;
    /** {@link RaStickyEventBus#cacheNameFor(String)}. */
    public static final String RA_EVENTS = "ra-*-event";
    /** {@link RaActivityCacheNames#stickyCommands(String)} and {@link Ss7DialogCacheNames#RA_STICKY_COMMANDS}. */
    public static final String RA_STICKY_COMMANDS = "ra-*-sticky-cmd";

    /** Every name or pattern above. */
    public static final List<String> NAMES = List.of(CONTAINER_EVENT_INGRESS, RA_EVENTS, RA_STICKY_COMMANDS);

    private ClusterListenerCaches() {
    }

    /** The configuration a listener bus requests in cluster mode. */
    static Configuration configuration() {
        return builder().build();
    }

    /** Add the templates to a configuration that has not built a cache manager yet. */
    static void defineTemplates(ConfigurationBuilderHolder holder) {
        for (String name : NAMES) {
            holder.newConfigurationBuilder(name).read(configuration()).template(isWildcard(name));
        }
    }

    /** Add the templates to a running cache manager (adopted managers). */
    static void defineTemplates(EmbeddedCacheManager manager) {
        for (String name : NAMES) {
            if (manager.getCacheConfiguration(name) == null) {
                manager.defineConfiguration(name, builder().template(isWildcard(name)).build());
            }
        }
    }

    private static boolean isWildcard(String name) {
        return name.indexOf('*') >= 0;
    }

    private static ConfigurationBuilder builder() {
        ConfigurationBuilder b = new ConfigurationBuilder();
        b.clustering().cacheMode(CacheMode.DIST_SYNC).stateTransfer().awaitInitialTransfer(false);
        return b;
    }
}
