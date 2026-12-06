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

import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.microjainslee.core.MicroSleeConfiguration;

import org.infinispan.notifications.cachelistener.event.CacheEntryCreatedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Infinispan can notify a clustered listener twice for one write (a write retried across a
 * topology change). The sticky mailboxes remove an envelope only after delivering it, so a
 * repeated notification must not deliver it again (ActiveActiveTwoNodeLabTest, scenario B:
 * the owner consumed one envelope twice, ~1 run in 8).
 */
class StickyMailboxDuplicateNotificationTest {

    record Payload(String text) implements Serializable { }

    private ClusterManager manager;

    @AfterEach
    void stop() {
        if (manager != null) {
            manager.stop();
        }
    }

    @Test
    void aRepeatedCreateNotificationDeliversTheEnvelopeOnce() throws Exception {
        // A one-member cluster: the ingress cache is clustered (DIST_SYNC).
        manager = new ClusterManager(MicroSleeConfiguration.builder()
                .clusterEnabled(true)
                .clusterStack("tcp")
                .clusterInitialHosts("127.0.0.1[" + (7800 + (int) (Math.random() * 200)) + "]")
                .nodeId("dup-node")
                .build(), null);
        manager.start();
        AtomicInteger deliveries = new AtomicInteger();
        ContainerStickyEventIngress ingress = new ContainerStickyEventIngress(
                manager, "dup-node", (activity, payload) -> deliveries.incrementAndGet());
        ingress.start();
        try {
            StickyEventEnvelope env = StickyEventEnvelope.of("dup-node", "peer", "dialog-1",
                    "ra-jss7", "Service", new Payload("x"));
            CacheEntryCreatedEvent<String, StickyEventEnvelope> created = createdEvent(env);
            ingress.onCreated(created);
            ingress.onCreated(created);              // the retried write notifies again

            ingress.onCreated(createdEvent(StickyEventEnvelope.of("dup-node", "peer", "dialog-2",
                    "ra-jss7", "Service", new Payload("y"))));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (deliveries.get() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            Thread.sleep(200);                       // a second delivery of dialog-1 lands by now
            assertThat(deliveries.get()).as("one delivery per envelope").isEqualTo(2);

            // The retried write can re-create the entry after the first ack: the duplicate
            // notification must ack it again, or the envelope stays in the mailbox.
            var cache = manager.<String, StickyEventEnvelope>getCache(ContainerStickyEventIngress.CACHE_NAME,
                    org.infinispan.configuration.cache.CacheMode.DIST_SYNC);
            cache.put(env.envelopeId(), env);
            ingress.onCreated(created);
            long removedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cache.containsKey(env.envelopeId()) && System.nanoTime() < removedBy) {
                Thread.sleep(10);
            }
            assertThat(cache.containsKey(env.envelopeId())).as("re-created envelope acked").isFalse();
            assertThat(deliveries.get()).as("and still not delivered again").isEqualTo(2);
        } finally {
            ingress.stop();
        }
    }

    @Test
    void theWindowForgetsTheOldestIdsFirst() {
        ConsumedEnvelopes consumed = new ConsumedEnvelopes(2);
        assertThat(consumed.firstDelivery("a")).isTrue();
        assertThat(consumed.firstDelivery("a")).isFalse();
        assertThat(consumed.firstDelivery("b")).isTrue();
        assertThat(consumed.firstDelivery("c")).isTrue();   // "a" falls out of the window
        assertThat(consumed.firstDelivery("a")).isTrue();
        assertThat(consumed.firstDelivery("c")).isFalse();
    }

    @SuppressWarnings("unchecked")
    private static CacheEntryCreatedEvent<String, StickyEventEnvelope> createdEvent(StickyEventEnvelope env) {
        return (CacheEntryCreatedEvent<String, StickyEventEnvelope>) Proxy.newProxyInstance(
                CacheEntryCreatedEvent.class.getClassLoader(),
                new Class<?>[] { CacheEntryCreatedEvent.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "isPre" -> false;
                    case "getKey" -> env.envelopeId();
                    case "getValue" -> env;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "created(" + env.envelopeId() + ")";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
