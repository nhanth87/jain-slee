/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.DurableProfileStore;
import com.microjainslee.api.ProfileAbstractCmp;
import com.microjainslee.api.ProfileAlreadyExistsException;
import com.microjainslee.api.ProfileID;
import com.microjainslee.api.ProfileMutation;
import com.microjainslee.api.ProfileNotFoundException;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.core.InMemoryProfileFacility;
import com.microjainslee.core.MicroSleeConfiguration;
import com.microjainslee.core.MicroSleeContainer;

/** User profiles shared by real JGroups members: one balance, whichever node serves the user. */
class SharedProfilesTest {

    private static final String USERS = "Users";
    private static final ProfileID ALICE = new ProfileID(USERS, "alice");

    public static class UserProfile extends ProfileAbstractCmp {
    }

    @TempDir
    Path tempDir;

    private final List<InMemoryProfileFacility> facilities = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        System.clearProperty(ClusteredProfileStore.PROP_SPLIT);
        facilities.forEach(InMemoryProfileFacility::shutdown);
    }

    private InProcessCluster cluster(String... nodes) throws Exception {
        return new InProcessCluster(tempDir.resolve("ping"), "profiles-" + System.nanoTime(), nodes);
    }

    private InMemoryProfileFacility facility(ClusterManager node) {
        InMemoryProfileFacility f = new InMemoryProfileFacility();
        facilities.add(f);
        f.setSharedStore(new ClusteredProfileStore(node, List.of("Dialogs")));
        f.createProfileTable(USERS, UserProfile.class);
        f.registerIndex(USERS, "plan");
        return f;
    }

    @Test
    @DisplayName("a user created and changed on one node is the same user on the other")
    void oneUserOnBothNodes() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            InMemoryProfileFacility a = facility(cluster.node(0));
            InMemoryProfileFacility b = facility(cluster.node(1));

            a.createProfile(USERS, "alice", UserProfile.class);
            assertThat(b.profileExists(ALICE)).as("create returns when every node has the row").isTrue();
            assertThat(b.getProfile(ALICE).getProfile()).isInstanceOf(UserProfile.class);
            assertThatThrownBy(() -> b.createProfile(USERS, "alice", UserProfile.class))
                    .isInstanceOf(ProfileAlreadyExistsException.class);

            a.writeField(ALICE, "plan", "GOLD");
            assertThat(a.readField(ALICE, "plan")).isEqualTo("GOLD");
            await(() -> "GOLD".equals(b.readField(ALICE, "plan")), 5);
            assertThat(b.findProfilesByAttribute(USERS, "plan", "GOLD")).hasSize(1);

            b.writeField(ALICE, "avatar", new byte[] {1, 2});
            a.writeField(ALICE, "language", "vi");      // the same row, another field, same moment
            await(() -> a.readField(ALICE, "avatar") != null && b.readField(ALICE, "language") != null, 5);
            assertThat(a.addToLong(ALICE, "balance", 5)).as("rows with byte[] values can be replaced").isEqualTo(5);

            b.removeProfile(ALICE);
            assertThat(a.profileExists(ALICE)).isFalse();
            assertThat(a.findProfilesByAttribute(USERS, "plan", "GOLD")).isEmpty();
            assertThatThrownBy(() -> a.addToLong(ALICE, "balance", 1)).isInstanceOf(ProfileNotFoundException.class);
        }
    }

    @Test
    @DisplayName("both nodes charge one balance at once: nothing is lost, nothing is counted twice")
    void concurrentCharges() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            List<InMemoryProfileFacility> nodes = List.of(facility(cluster.node(0)), facility(cluster.node(1)));
            nodes.get(0).createProfile(USERS, "alice", UserProfile.class);
            int threads = 8;
            int perThread = 250;
            AtomicInteger claims = new AtomicInteger();
            List<Future<?>> running = new ArrayList<>();
            long start = System.nanoTime();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (InMemoryProfileFacility node : nodes) {
                    for (int t = 0; t < threads; t++) {
                        running.add(pool.submit(() -> {
                            for (int i = 0; i < perThread; i++) {
                                node.addToLong(ALICE, "balance", 1);
                                if (node.compareAndSetField(ALICE, "claim-" + i, null, "mine")) {
                                    claims.incrementAndGet();
                                }
                            }
                        }));
                    }
                }
            }
            for (Future<?> f : running) {
                f.get();
            }
            System.out.printf("shared profile, one hot row: %d atomic operations in %d ms%n",
                    4 * threads * perThread, (System.nanoTime() - start) / 1_000_000);
            for (InMemoryProfileFacility node : nodes) {
                assertThat(node.readField(ALICE, "balance")).isEqualTo((long) 2 * threads * perThread);
            }
            assertThat(claims.get()).as("each claim has one winner").isEqualTo(perThread);
        }
    }

    @Test
    @DisplayName("a field set just before an atomic operation is part of it")
    void writesKeepTheirOrder() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            InMemoryProfileFacility a = facility(cluster.node(0));
            InMemoryProfileFacility b = facility(cluster.node(1));
            a.createProfile(USERS, "alice", UserProfile.class);
            for (int i = 0; i < 300; i++) {
                a.writeField(ALICE, "balance", 100L);
                assertThat(a.addToLong(ALICE, "balance", -i)).isEqualTo(100L - i);
                assertThat(b.readField(ALICE, "balance")).isEqualTo(100L - i);
            }
            a.writeField(ALICE, "balance", 7L);
            a.flushSync(1, TimeUnit.SECONDS);
            assertThat(b.readField(ALICE, "balance")).isEqualTo(7L);
        }
    }

    @Test
    @DisplayName("a node that joins later has every user, indexed; a table marked local is not shared")
    void lateJoiner() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            InMemoryProfileFacility a = facility(cluster.node(0));
            a.createProfileTable("Dialogs");
            a.createProfile("Dialogs", "d1", UserProfile.class);
            for (int i = 0; i < 500; i++) {
                a.createProfile(USERS, "u" + i, UserProfile.class);
                a.writeField(new ProfileID(USERS, "u" + i), "plan", i % 2 == 0 ? "GOLD" : "FREE");
            }
            a.flushSync(5, TimeUnit.SECONDS);

            InMemoryProfileFacility b = facility(cluster.node(1));
            b.createProfileTable("Dialogs");
            assertThat(b.getProfileTable(USERS).getProfileCount()).isEqualTo(500);
            assertThat(b.findProfilesByAttribute(USERS, "plan", "GOLD")).hasSize(250)
                    .allSatisfy(p -> assertThat(p.getProfile()).isInstanceOf(UserProfile.class));
            assertThat(b.getProfileTable("Dialogs").getProfileCount()).isZero();
        }
    }

    @Test
    @DisplayName("a node dies: the survivor has the balance and goes on charging")
    void nodeDies() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            InMemoryProfileFacility a = facility(cluster.node(0));
            InMemoryProfileFacility b = facility(cluster.node(1));
            a.createProfile(USERS, "alice", UserProfile.class);
            a.addToLong(ALICE, "balance", 100);

            facilities.remove(a);
            cluster.kill(0);
            assertThat(b.addToLong(ALICE, "balance", -30)).isEqualTo(70);

            cluster.restart(0);
            cluster.awaitView(2, 20);
            InMemoryProfileFacility a2 = facility(cluster.node(0));
            assertThat(a2.readField(ALICE, "balance")).isEqualTo(70L);
        }
    }

    @Test
    @DisplayName("split, mode available: both sides go on, the newest version stays on both")
    void splitAvailable() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            InMemoryProfileFacility a = facility(cluster.node(0));
            InMemoryProfileFacility b = facility(cluster.node(1));
            for (String user : List.of("alice", "bob")) {
                a.createProfile(USERS, user, UserProfile.class);
            }
            cluster.isolate(0);
            await(() -> cluster.viewSize(0) == 1 && cluster.viewSize(1) == 1, 30);

            ProfileID bob = new ProfileID(USERS, "bob");
            a.addToLong(ALICE, "balance", 1);
            a.createProfile(USERS, "carol", UserProfile.class);
            Thread.sleep(5);
            b.addToLong(ALICE, "balance", 2);
            b.addToLong(bob, "balance", 3);
            Thread.sleep(5);
            a.addToLong(bob, "balance", 4);

            cluster.heal(0);
            await(() -> cluster.viewSize(0) == 2 && cluster.viewSize(1) == 2, 60);
            for (InMemoryProfileFacility node : List.of(a, b)) {
                await(() -> Long.valueOf(2).equals(node.readField(ALICE, "balance"))
                        && Long.valueOf(4).equals(node.readField(bob, "balance"))
                        && node.profileExists(new ProfileID(USERS, "carol")), 30);
            }
            assertThat(a.addToLong(ALICE, "balance", 1)).isEqualTo(3);
            assertThat(b.readField(ALICE, "balance")).isEqualTo(3L);
        }
    }

    @Test
    @DisplayName("split, mode fenced: the node that is cut off cannot change a balance")
    void splitFenced() throws Exception {
        System.setProperty(ClusteredProfileStore.PROP_SPLIT, "fenced");
        try (InProcessCluster cluster = cluster("a", "b", "w")) {
            ClusterWitness.start(cluster.node(2), List.of());
            InMemoryProfileFacility a = facility(cluster.node(0));
            InMemoryProfileFacility b = facility(cluster.node(1));
            a.createProfile(USERS, "alice", UserProfile.class);
            a.addToLong(ALICE, "balance", 100);
            await(() -> cluster.node(2).getCacheManager().isRunning(ClusteredProfileStore.CACHE_NAME), 10);
            assertThat(cluster.node(2).getCacheManager().getCache(ClusteredProfileStore.CACHE_NAME)
                    .getAdvancedCache().getDataContainer().size()).as("the witness votes but keeps no users").isZero();

            cluster.isolate(0);
            await(() -> cluster.viewSize(0) == 1 && cluster.viewSize(1) == 2, 30);
            await(() -> refused(a), 10);
            assertThat(a.readField(ALICE, "balance")).as("reading still works").isEqualTo(100L);
            assertThat(b.addToLong(ALICE, "balance", -60)).isEqualTo(40);

            cluster.heal(0);
            await(() -> cluster.viewSize(0) == 3 && cluster.viewSize(1) == 3, 60);
            await(() -> Long.valueOf(40).equals(a.readField(ALICE, "balance")), 30);
            await(() -> !refused(a), 30);
            assertThat(a.addToLong(ALICE, "balance", -1)).isEqualTo(39);
            assertThat(b.readField(ALICE, "balance")).isEqualTo(39L);

            // A crash of one node leaves node + witness: a majority, so the other goes on.
            facilities.remove(a);
            cluster.kill(0);
            await(() -> !refused(b), 30);
            assertThat(b.addToLong(ALICE, "balance", -1)).isEqualTo(38);
        }
    }

    private static boolean refused(InMemoryProfileFacility f) {
        try {
            f.writeField(ALICE, "probe", "x");
            return false;
        } catch (IllegalStateException e) {
            return true;
        }
    }

    // ------------------------------------------------------------------ with a durable store

    @Test
    @DisplayName("a node back from the dead does not bring its old rows; a restart of all nodes keeps the newest")
    void durableCopies() throws Exception {
        Disk diskA = new Disk();
        Disk diskB = new Disk();
        ProfileID bob = new ProfileID(USERS, "bob");
        try (InProcessCluster cluster = cluster("a", "b")) {
            InMemoryProfileFacility a = durable(cluster.node(0), diskA);
            InMemoryProfileFacility b = durable(cluster.node(1), diskB);
            a.createProfile(USERS, "alice", UserProfile.class);
            a.createProfile(USERS, "bob", UserProfile.class);
            a.addToLong(ALICE, "balance", 100);
            a.flushSync(1, TimeUnit.SECONDS);
            b.flushSync(1, TimeUnit.SECONDS);
            assertThat(diskB.rows.get(ALICE)).as("every node saves the whole table").containsEntry("balance", 100L);

            facilities.remove(a);
            cluster.kill(0);
            b.addToLong(ALICE, "balance", -30);
            b.removeProfile(bob);
            b.flushSync(1, TimeUnit.SECONDS);

            cluster.restart(0);
            cluster.awaitView(2, 20);
            InMemoryProfileFacility a2 = durable(cluster.node(0), diskA);
            assertThat(a2.readField(ALICE, "balance")).isEqualTo(70L);
            assertThat(a2.profileExists(bob)).as("removed while this node was down").isFalse();
            a2.flushSync(1, TimeUnit.SECONDS);
            assertThat(diskA.rows).doesNotContainKey(bob);
            facilities.remove(a2);
            cluster.kill(0);
            b.addToLong(ALICE, "balance", -20);         // only on b's disk
            b.flushSync(1, TimeUnit.SECONDS);
            facilities.remove(b);
        }
        try (InProcessCluster cluster = cluster("a", "b")) {
            InMemoryProfileFacility a = durable(cluster.node(0), diskA);
            assertThat(a.readField(ALICE, "balance")).as("the only copy so far").isEqualTo(70L);
            InMemoryProfileFacility b = durable(cluster.node(1), diskB);
            assertThat(a.readField(ALICE, "balance")).isEqualTo(50L);
            assertThat(b.readField(ALICE, "balance")).isEqualTo(50L);
            assertThat(a.getProfile(ALICE).getProfile()).isInstanceOf(UserProfile.class);
        }
    }

    private InMemoryProfileFacility durable(ClusterManager node, Disk disk) {
        InMemoryProfileFacility f = facility(node);
        f.setDurableStore(disk);
        f.rehydrateFromDurableStore();
        return f;
    }

    private static final class Disk implements DurableProfileStore {
        final Map<ProfileID, Map<String, Object>> rows = new ConcurrentHashMap<>();

        @Override
        public void storeBatch(List<ProfileMutation> mutations) {
            for (ProfileMutation m : mutations) {
                if (m.getType() == ProfileMutation.Type.DELETE) {
                    remove(m.getId());
                } else {
                    storeFields(m.getId(), m.getFields());
                }
            }
        }

        @Override
        public Map<String, Map<String, Object>> loadTable(String tableName) {
            Map<String, Map<String, Object>> out = new HashMap<>();
            rows.forEach((id, fields) -> {
                if (id.getProfileTableName().equals(tableName)) {
                    out.put(id.getProfileName(), fields);
                }
            });
            return out;
        }

        @Override
        public Map<String, Object> loadFields(ProfileID id) {
            return rows.get(id);
        }

        @Override
        public void storeFields(ProfileID id, Map<String, Object> fields) {
            rows.put(id, new HashMap<>(fields));
        }

        @Override
        public void remove(ProfileID id) {
            rows.remove(id);
        }
    }

    // ------------------------------------------------------------------ through an SBB

    record Charge(boolean fail) implements SleeEvent {
    }

    static final class ChargingSbb implements Sbb, SleeEventHandler {
        final InMemoryProfileFacility profiles;
        final CountDownLatch written = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final CountDownLatch failed = new CountDownLatch(1);

        ChargingSbb(InMemoryProfileFacility profiles) {
            this.profiles = profiles;
        }

        @Override
        public void onEvent(SleeEvent event, ActivityContextInterface aci) {
            if (event instanceof Charge charge) {
                profiles.writeField(ALICE, "plan", charge.fail() ? "BROKEN" : "GOLD");
                written.countDown();
                try {
                    go.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (charge.fail()) {
                    throw new IllegalStateException("handler fails after the write");
                }
            }
        }

        @Override
        public void sbbExceptionThrown(Exception e, Object event, ActivityContextInterface aci) {
            failed.countDown();
        }
    }

    @Test
    @DisplayName("sharedProfiles(true): a handler's write reaches the other node when it commits, never when it fails")
    void commitAndRollback() throws Exception {
        try (InProcessCluster cluster = cluster("a", "b")) {
            MicroSleeContainer container = new MicroSleeContainer(
                    MicroSleeConfiguration.builder().sharedProfiles(true).build());
            container.bindCluster(cluster.node(0));
            container.getProfileFacility().createProfileTable(USERS);
            container.start();
            try {
                InMemoryProfileFacility a = (InMemoryProfileFacility) container.getProfileFacility();
                assertThat(a.isShared()).isTrue();
                InMemoryProfileFacility b = facility(cluster.node(1));
                a.createProfile(USERS, "alice", UserProfile.class);
                a.writeField(ALICE, "plan", "FREE");
                await(() -> "FREE".equals(b.readField(ALICE, "plan")), 5);

                for (boolean fail : new boolean[] {true, false}) {
                    ChargingSbb sbb = new ChargingSbb(a);
                    var local = container.registerSbb("charging-" + fail, sbb);
                    var aci = container.createActivityContext("ac-" + fail);
                    container.attach("ac-" + fail, local);
                    container.routeEvent(new Charge(fail), aci);
                    assertThat(sbb.written.await(5, TimeUnit.SECONDS)).isTrue();
                    a.addToLong(ALICE, "visits", 1);            // another thread, the same row
                    Thread.sleep(50);
                    assertThat(a.readField(ALICE, "plan")).as("visible on this node").isEqualTo(fail ? "BROKEN" : "GOLD");
                    assertThat(b.readField(ALICE, "plan")).as("not committed yet").isEqualTo("FREE");
                    sbb.go.countDown();
                    if (fail) {
                        assertThat(sbb.failed.await(5, TimeUnit.SECONDS)).isTrue();
                        await(() -> "FREE".equals(a.readField(ALICE, "plan")), 5);
                        Thread.sleep(50);
                        assertThat(b.readField(ALICE, "plan")).isEqualTo("FREE");
                    } else {
                        await(() -> "GOLD".equals(b.readField(ALICE, "plan")), 5);
                    }
                }
                assertThat(b.readField(ALICE, "visits")).isEqualTo(2L);
            } finally {
                container.stop();
            }
        }
    }

    @Test
    @DisplayName("sharedProfiles(true) without a cluster refuses to start")
    void needsACluster() {
        MicroSleeContainer container = new MicroSleeContainer(
                MicroSleeConfiguration.builder().sharedProfiles(true).build());
        assertThatThrownBy(container::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("needs a cluster");
    }

    private static void await(BooleanSupplier condition, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not reached in " + seconds + " s").isLessThan(deadline);
            Thread.sleep(5);
        }
    }
}
