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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Three cluster members in three JVMs on loopback, and real signals: SIGKILL, SIGSTOP,
 * SIGCONT. {@link FailureDetectionProcessTest} runs the short version; {@link #main} the
 * full measurement:
 * <pre>java -cp &lt;test classpath&gt; com.microjainslee.cluster.FdLab [runs] [saturationSeconds] [-Dkey=value …]</pre>
 *
 * <p>Children never outlive the lab: {@link #close} and a shutdown hook SIGKILL them (that
 * also ends a stopped process), a child exits when its stdin closes, and where
 * {@code setpriv} exists the kernel kills it with the parent.
 */
final class FdLab implements AutoCloseable {

    record Event(long at, String text) { }

    final class Node {
        final String name;
        final int port;
        final List<Event> events = new ArrayList<>();
        Process process;

        Node(String name, int port) {
            this.name = name;
            this.port = port;
        }

        void send(String command) throws IOException {
            OutputStream out = process.getOutputStream();
            out.write((command + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private void read(Process from) {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(from.getInputStream()))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("EVT ")) {
                        int sp = line.indexOf(' ', 4);
                        add(new Event(Long.parseLong(line.substring(4, sp)), line.substring(sp + 1)));
                    } else if (Boolean.getBoolean("fd.lab.verbose")) {
                        System.out.println("[" + name + "] " + line);
                    }
                }
            } catch (IOException closed) {
                // the process is gone
            }
        }

        private void add(Event e) {
            synchronized (events) {
                events.add(e);
                events.notifyAll();
            }
            if (Boolean.getBoolean("fd.lab.verbose")) {
                System.out.println("[" + name + "] " + e.at() + " " + e.text());
            }
        }

        List<Event> since(long at) {
            synchronized (events) {
                return events.stream().filter(e -> e.at() >= at).toList();
            }
        }

        /** First matching event at or after {@code from}, waiting up to {@code timeoutMs}. */
        Event await(long from, long timeoutMs, Predicate<String> match, String what) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            synchronized (events) {
                while (true) {
                    for (Event e : events) {
                        if (e.at() >= from && match.test(e.text())) {
                            return e;
                        }
                    }
                    long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (left <= 0) {
                        throw new AssertionError(name + ": no " + what + " within " + timeoutMs + " ms; events since: "
                                + events.stream().filter(e -> e.at() >= from).toList());
                    }
                    events.wait(left);
                }
            }
        }

        Event awaitView(long from, long timeoutMs, int size) throws InterruptedException {
            return await(from, timeoutMs, t -> t.startsWith("VIEW " + size + " "), "view of " + size);
        }

        String stats() throws Exception {
            long now = System.currentTimeMillis();
            send("stats");
            return await(now, 10_000, t -> t.startsWith("STATS"), "stats").text();
        }

        long stat(String key) throws Exception {
            return value(stats(), key);
        }
    }

    final List<Node> nodes = new ArrayList<>();
    private final List<Process> burners = new ArrayList<>();
    private final List<String> childProperties;
    private final String hosts;
    private final Thread hook = new Thread(this::killAll, "fdlab-kill");

    /**
     * @param extraHosts      further TCPPING entries (a host that is down), or empty
     * @param childProperties {@code -Dkey=value} for every member
     */
    FdLab(String extraHosts, String... childProperties) throws Exception {
        this.childProperties = List.of(childProperties);
        List<String> h = new ArrayList<>();
        for (String name : List.of("lab-a", "lab-b", "lab-w")) {
            Node n = new Node(name, freePort());
            nodes.add(n);
            h.add("127.0.0.1[" + n.port + "]");
        }
        if (!extraHosts.isBlank()) {
            h.add(extraHosts);
        }
        this.hosts = String.join(",", h);
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            for (Node n : nodes) {
                start(n);
            }
            awaitFullView(60_000);
        } catch (Throwable t) {
            close();
            throw t;
        }
    }

    void start(Node n) throws Exception {
        List<String> cmd = new ArrayList<>();
        if (Files.isExecutable(Path.of("/usr/bin/setpriv"))) {
            cmd.addAll(List.of("/usr/bin/setpriv", "--pdeathsig", "KILL"));
        }
        cmd.addAll(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms128m", "-Xmx256m", "-XX:+UseSerialGC", "-Djava.net.preferIPv4Stack=true",
                "-Dlog4j2.level=" + System.getProperty("fd.lab.log", "ERROR"),
                "-Dlab.node=" + n.name, "-Dlab.hosts=" + hosts,
                "-Djgroups.bind.address=127.0.0.1", "-Djgroups.bind.port=" + n.port));
        cmd.addAll(childProperties);
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), FdLabNode.class.getName()));
        long from = System.currentTimeMillis();
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        n.process = p;
        Thread reader = new Thread(() -> n.read(p), "fdlab-read-" + n.name);
        reader.setDaemon(true);
        reader.start();
        n.await(from, 60_000, t -> t.startsWith("UP "), "start");
    }

    void awaitFullView(long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (nodes.stream().allMatch(n -> lastViewSize(n) == nodes.size())) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no view of " + nodes.size() + ": "
                + nodes.stream().map(n -> n.name + "=" + lastViewSize(n)).toList());
    }

    private static int lastViewSize(Node n) {
        int size = 0;
        for (Event e : n.since(0)) {
            if (e.text().startsWith("VIEW ")) {
                size = Integer.parseInt(e.text().split(" ")[1]);
            } else if (e.text().startsWith("UP members=")) {
                size = Integer.parseInt(e.text().substring("UP members=".length()));
            }
        }
        return size;
    }

    static long signal(Node n, String signal) throws Exception {
        long at = System.currentTimeMillis();
        int rc = new ProcessBuilder("kill", "-" + signal, Long.toString(n.process.pid())).inheritIO().start().waitFor();
        if (rc != 0) {
            throw new IOException("kill -" + signal + " " + n.name + " -> " + rc);
        }
        return at;
    }

    /** Busy processes: {@code threads} spinning threads in one JVM of normal priority. */
    void saturate(int threads) throws IOException {
        List<String> cmd = new ArrayList<>();
        if (Files.isExecutable(Path.of("/usr/bin/setpriv"))) {
            cmd.addAll(List.of("/usr/bin/setpriv", "--pdeathsig", "KILL"));
        }
        cmd.addAll(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Burner.class.getName(), Integer.toString(threads)));
        burners.add(new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
    }

    void stopSaturation() {
        burners.forEach(Process::destroyForcibly);
        burners.clear();
    }

    private void killAll() {
        for (Node n : nodes) {
            if (n.process != null) {
                n.process.destroyForcibly();
            }
        }
        stopSaturation();
    }

    @Override
    public void close() {
        killAll();
        for (Node n : nodes) {
            try {
                if (n.process != null && !n.process.waitFor(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(n.name + " survived SIGKILL");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException exiting) {
            // the hook is running
        }
    }

    // ── scenarios ─────────────────────────────────────────────────────────────

    /** Milliseconds after the signal. */
    record Outage(long view, long takeover, long longestStall) { }

    /** SIGKILL or SIGSTOP {@code victim}; both others must exclude it, {@code survivor} takes its lease over. */
    Outage outage(Node victim, Node survivor, String signal, String key, long timeoutMs) throws Exception {
        long t0 = System.currentTimeMillis();
        victim.send("hold " + key);
        victim.await(t0, 10_000, t -> t.equals("HOLD " + key + " true"), "claim");
        survivor.send("standby " + key);
        survivor.send("reset");
        Thread.sleep(300 + (long) (Math.random() * 700));        // not in phase with the heartbeats
        long at = signal(victim, signal);
        long view = 0;
        for (Node n : nodes) {
            if (n != victim) {
                view = Math.max(view, n.awaitView(at, timeoutMs, nodes.size() - 1).at());
            }
        }
        long takeover = survivor.await(at, timeoutMs, t -> t.equals("TAKEOVER " + key), "takeover").at();
        return new Outage(view - at, takeover - at, survivor.stat("probeMaxMs"));
    }

    /**
     * What the two healthy members see of each other while {@code victim} is frozen and both
     * keep writing: the longest silence between them, wrong views, and what stays behind.
     */
    record Isolation(long healthyGap, long asyncCaller, long wrongViews, long exclusion, long senderThreads,
            double survivorCores) { }

    Isolation frozenPeerUnderLoad(Node victim, int writesPerSecond, int bytes, long timeoutMs) throws Exception {
        List<Node> healthy = nodes.stream().filter(n -> n != victim).toList();
        for (Node n : nodes) {
            n.send("load " + (n == victim ? 1 : writesPerSecond) + " " + bytes);
        }
        Thread.sleep(3_000);
        for (Node n : healthy) {
            n.send("reset");
        }
        Thread.sleep(200);
        long at = signal(victim, "STOP");
        String expected = "VIEW 2 " + String.join(",", healthy.stream().map(n -> n.name).sorted().toList());
        long excluded = 0;
        for (Node n : healthy) {
            excluded = Math.max(excluded, n.await(at, timeoutMs, t -> t.equals(expected), expected).at());
        }
        Thread.sleep(3_000);
        long gap = 0;
        long wrong = 0;
        long caller = 0;
        long threads = 0;
        double cores = 0;
        for (Node n : healthy) {
            Node other = healthy.get(0) == n ? healthy.get(1) : healthy.get(0);
            String s1 = n.stats();
            long t1 = System.nanoTime();
            Thread.sleep(2_000);
            String s2 = n.stats();
            cores = Math.max(cores, (value(s2, "cpuMs") - value(s1, "cpuMs")) * 1e6 / (System.nanoTime() - t1));
            gap = Math.max(gap, value(s1, "gap." + other.name));
            caller = Math.max(caller, value(s1, "loadMaxMs"));
            threads = Math.max(threads, value(s2, "senderThreads"));
            wrong += n.since(at).stream().filter(e -> e.text().startsWith("VIEW ") && !e.text().equals(expected)).count();
        }
        return new Isolation(gap, caller, wrong, excluded - at, threads, cores);
    }

    /** Milliseconds after SIGCONT; {@code zombie}: how long the resumed node still believed it owned the lease. */
    record Rejoin(long fullView, long zombie) { }

    Rejoin resume(Node victim, String key, long timeoutMs) throws Exception {
        long at = signal(victim, "CONT");
        long closed = victim.await(at, timeoutMs, t -> t.equals("FENCE " + key + " closed"), "fence").at();
        long full = 0;
        for (Node n : nodes) {
            full = Math.max(full, n.awaitView(at, timeoutMs, nodes.size()).at());
        }
        awaitFullView(timeoutMs);
        return new Rejoin(full - at, closed - at);
    }

    static long value(String stats, String key) {
        for (String part : stats.split(" ")) {
            if (part.startsWith(key + "=")) {
                return Long.parseLong(part.substring(key.length() + 1));
            }
        }
        throw new IllegalArgumentException(key + " not in " + stats);
    }

    private static int freePort() throws IOException {
        // FD_SOCK2 listens on port + 50000: stay low enough for that to be a valid port.
        for (int i = 0; i < 1000; i++) {
            int port = 7900 + (int) (Math.random() * 7000);
            try (ServerSocket s = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
                    ServerSocket fd = new ServerSocket(port + 50_000, 1, InetAddress.getByName("127.0.0.1"))) {
                return port;
            } catch (IOException taken) {
                // next
            }
        }
        throw new IOException("no free port");
    }

    static String summary(List<Long> values) {
        long[] v = values.stream().mapToLong(Long::longValue).sorted().toArray();
        return "median " + v[v.length / 2] + " max " + v[v.length - 1] + " " + Arrays.toString(v);
    }

    /** Spins; exits by itself so that a lost one cannot occupy the host for ever. */
    static final class Burner {
        public static void main(String[] args) throws Exception {
            for (int i = 0; i < Integer.parseInt(args[0]); i++) {
                Thread t = new Thread(() -> {
                    double x = 1;
                    while (x != 0) {
                        x = Math.sqrt(x + 1);
                    }
                });
                t.setDaemon(true);
                t.start();
            }
            Thread.sleep(300_000);
        }
    }

    public static void main(String[] args) throws Exception {
        List<String> props = Arrays.stream(args).filter(a -> a.startsWith("-D")).toList();
        List<String> plain = Arrays.stream(args).filter(a -> !a.startsWith("-D")).toList();
        int runs = plain.isEmpty() ? 5 : Integer.parseInt(plain.get(0));
        int saturationSeconds = plain.size() < 2 ? 60 : Integer.parseInt(plain.get(1));
        long timeout = Long.getLong("fd.lab.timeout.ms", 120_000L);
        if (Boolean.getBoolean("fd.lab.isolation")) {
            for (int i = 0; i < runs; i++) {
                try (FdLab lab = new FdLab(System.getProperty("fd.lab.extra.host", ""), props.toArray(String[]::new))) {
                    System.out.println("frozen peer under load " + props + ": " + lab.frozenPeerUnderLoad(
                            lab.nodes.get(0), Integer.getInteger("fd.lab.rate", 2000),
                            Integer.getInteger("fd.lab.bytes", 1000), timeout));
                }
            }
            return;
        }
        System.out.println("FdLab runs=" + runs + " saturation=" + saturationSeconds + "s children=" + props);

        List<Long> killView = new ArrayList<>();
        List<Long> killTakeover = new ArrayList<>();
        List<Long> stopView = new ArrayList<>();
        List<Long> stopTakeover = new ArrayList<>();
        List<Long> stall = new ArrayList<>();
        List<Long> rejoin = new ArrayList<>();
        List<Long> zombie = new ArrayList<>();
        try (FdLab lab = new FdLab("", props.toArray(String[]::new))) {
            Node a = lab.nodes.get(0);
            Node b = lab.nodes.get(1);
            b.send("probe");
            a.send("probe");
            for (int i = 0; i < runs; i++) {
                Node victim = i % 2 == 0 ? a : b;                // the coordinator, then a plain member
                Node survivor = victim == a ? b : a;
                Outage o = lab.outage(victim, survivor, "KILL", "kill-" + i, timeout);
                killView.add(o.view());
                killTakeover.add(o.takeover());
                lab.start(victim);
                victim.send("probe");
                lab.awaitFullView(60_000);
                Thread.sleep(1_000);
            }
            for (int i = 0; i < runs; i++) {
                Node victim = i % 2 == 0 ? a : b;
                Node survivor = victim == a ? b : a;
                Outage o = lab.outage(victim, survivor, "STOP", "stop-" + i, timeout);
                stopView.add(o.view());
                stopTakeover.add(o.takeover());
                stall.add(o.longestStall());
                Thread.sleep(500);
                Rejoin r = lab.resume(victim, "stop-" + i, timeout);
                rejoin.add(r.fullView());
                zombie.add(r.zombie());
                Thread.sleep(1_000);
            }
            System.out.println("SIGKILL view ms:      " + summary(killView));
            System.out.println("SIGKILL takeover ms:  " + summary(killTakeover));
            System.out.println("SIGSTOP view ms:      " + summary(stopView));
            System.out.println("SIGSTOP takeover ms:  " + summary(stopTakeover));
            System.out.println("SIGSTOP sync caller longest stall ms: " + summary(stall));
            System.out.println("SIGCONT full view ms: " + summary(rejoin));
            System.out.println("SIGCONT zombie ms:    " + summary(zombie));

            if (saturationSeconds > 0) {
                int cores = Runtime.getRuntime().availableProcessors();
                for (Node n : lab.nodes) {
                    n.send("load 300 400");
                    n.send("reset");
                }
                long from = System.currentTimeMillis();
                long suspectsBefore = 0;
                for (Node n : lab.nodes) {
                    suspectsBefore += n.stat("suspects");
                }
                lab.saturate(cores * 4);
                Thread.sleep(saturationSeconds * 1000L);
                long views = 0;
                long suspects = -suspectsBefore;
                for (Node n : lab.nodes) {
                    String s = n.stats();
                    suspects += value(s, "suspects");
                    views += n.since(from).stream().filter(e -> e.text().startsWith("VIEW")).count();
                    System.out.println("saturated " + n.name + ": " + s);
                }
                lab.stopSaturation();
                System.out.println("SATURATION " + saturationSeconds + " s, " + cores * 4 + " spinning threads on "
                        + cores + " cores: suspicions=" + suspects + " viewChanges=" + views);
            }
        }
    }
}
