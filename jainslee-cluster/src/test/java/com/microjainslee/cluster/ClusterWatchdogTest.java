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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClusterWatchdogTest {

    @TempDir
    Path tempDir;

    /** Records what systemd would receive. */
    private static final class Recorder implements ClusterWatchdog.Notifications {
        final List<String> sent = new CopyOnWriteArrayList<>();
        boolean enabled = true;

        @Override public boolean enabled() { return enabled; }
        @Override public boolean ready() { return sent.add("READY"); }
        @Override public boolean watchdog() { return sent.add("PING"); }
        @Override public boolean stopping() { return sent.add("STOPPING"); }
        @Override public void close() { }

        long pings() { return sent.stream().filter("PING"::equals).count(); }
    }

    @Test
    void readyComesFirstThenPingsThenStopping() throws Exception {
        Recorder out = new Recorder();
        ClusterWatchdog dog = new ClusterWatchdog("t", out, 20, 500, () -> { }, () -> null);
        dog.start();
        await(() -> out.pings() >= 3);
        dog.close();
        assertThat(out.sent.getFirst()).isEqualTo("READY");
        assertThat(out.sent.getLast()).isEqualTo("STOPPING");
    }

    @Test
    void aHangingCheckWithholdsThePingUntilItReturns() throws Exception {
        Recorder out = new Recorder();
        CountDownLatch release = new CountDownLatch(1);
        boolean[] hang = new boolean[1];
        try (ClusterWatchdog dog = new ClusterWatchdog("t", out, 20, 100, () -> {
            if (hang[0]) {
                release.await();
            }
        }, () -> null)) {
            dog.start();
            await(() -> out.pings() >= 2);
            hang[0] = true;
            await(() -> dog.failedProbes() == 1);
            long stuck = out.pings();
            Thread.sleep(400);
            assertThat(out.pings()).isEqualTo(stuck);
            hang[0] = false;
            release.countDown();
            await(() -> out.pings() > stuck);
        }
    }

    @Test
    void aDeadlockAndAFailedFirstProbeAreReported() {
        Recorder out = new Recorder();
        ClusterWatchdog dog = new ClusterWatchdog("t", out, 20, 500, () -> { }, () -> new long[] {1, 2});
        assertThatThrownBy(dog::start).hasMessageContaining("deadlock");
        assertThat(out.sent).isEmpty();
    }

    @Test
    void withoutANotifySocketNothingRuns() {
        ClusterWatchdog dog = new ClusterWatchdog("t", SystemdNotify.fromSocket(null), 20, 500, () -> {
            throw new AssertionError("must not be called");
        }, () -> null);
        dog.start();
        assertThat(dog.isEnabled()).isFalse();
        dog.close();
    }

    @Test
    void aMemberInTheMinorityKeepsPinging() throws Exception {
        try (InProcessCluster cluster = new InProcessCluster(tempDir.resolve("p"), "dog-" + System.nanoTime(),
                "wd-a", "wd-b", "wd-w")) {
            RaDialogLeaseCaches a = RaDialogLeaseCaches.createUnscheduled(cluster.node(0), "jss7", 60_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(1), "jss7", 60_000);
            RaDialogLeaseCaches.createUnscheduled(cluster.node(2), "jss7", 60_000);
            Recorder out = new Recorder();
            try (ClusterWatchdog dog = new ClusterWatchdog("t", out, 50, 2_000,
                    ClusterWatchdog.clusterAlive(cluster.node(0)), ClusterWatchdog::findDeadlockedThreads)) {
                dog.start();
                cluster.isolate(0);
                await(() -> cluster.viewSize(0) == 1 && !a.available());
                long before = out.pings();
                await(() -> out.pings() >= before + 5);
                assertThat(dog.failedProbes()).isZero();
                cluster.heal(0);
            }
            cluster.kill(0);
            assertThatThrownBy(() -> ClusterWatchdog.clusterAlive(cluster.node(0)).check())
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** The real datagrams, on a path and on an abstract address. */
    @Test
    void datagramsReachAUnixSocket() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")), "python3 not present");
        for (String address : List.of(tempDir.resolve("notify").toString(), "@mjs-notify-" + System.nanoTime())) {
            Process p = new ProcessBuilder("/usr/bin/python3", "-I", "-c", """
                    import socket, sys
                    a = sys.argv[1]
                    s = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
                    s.settimeout(20)
                    s.bind('\\0' + a[1:] if a[0] == '@' else a)
                    print('bound', flush=True)
                    for _ in range(3):
                        print(s.recv(100).decode(), flush=True)
                    """, address).redirectErrorStream(true).start();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                assertThat(in.readLine()).isEqualTo("bound");
                SystemdNotify notify = SystemdNotify.fromSocket(address);
                assertThat(notify.ready()).isTrue();
                assertThat(notify.watchdog()).isTrue();
                assertThat(notify.stopping()).isTrue();
                notify.close();
                assertThat(in.readLine()).isEqualTo("READY=1");
                assertThat(in.readLine()).isEqualTo("WATCHDOG=1");
                assertThat(in.readLine()).isEqualTo("STOPPING=1");
            } finally {
                p.destroyForcibly();
            }
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not reached").isLessThan(deadline);
            Thread.sleep(10);
        }
    }
}
