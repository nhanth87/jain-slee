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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** Three JVMs and real signals; {@link FdLab#main} measures the same over many runs. */
class FailureDetectionProcessTest {

    @Test
    void killedAndFrozenMembersAreReplacedAndAThawedOneStaysFenced() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/kill")) || Files.isExecutable(Path.of("/bin/kill")));
        try (FdLab lab = new FdLab("")) {
            FdLab.Node a = lab.nodes.get(0);
            FdLab.Node b = lab.nodes.get(1);
            b.send("probe");
            FdLab.Outage kill = lab.outage(a, b, "KILL", "k", 30_000);
            assertThat(kill.takeover()).as("SIGKILL to takeover").isLessThan(5_000);
            lab.start(a);
            lab.awaitFullView(30_000);
            Thread.sleep(1_000);

            FdLab.Outage stop = lab.outage(a, b, "STOP", "s", 30_000);
            assertThat(stop.takeover()).as("SIGSTOP to takeover").isLessThan(9_000);
            long thawed = System.currentTimeMillis();
            FdLab.Rejoin rejoin = lab.resume(a, "s", 30_000);
            assertThat(rejoin.zombie()).as("thawed owner still believed in its lease").isLessThan(500);
            Thread.sleep(2_000);
            assertThat(a.since(thawed)).noneMatch(e -> e.text().equals("FENCE s open"));
        }
    }

    /** Back in the view, but the leases it lost are not repaired yet: it must not trust them. */
    @Test
    void theFenceStaysClosedUntilTheLeasesAreRepaired() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/kill")) || Files.isExecutable(Path.of("/bin/kill")));
        try (FdLab lab = new FdLab("", "-Dlab.beat=2")) {
            FdLab.Node a = lab.nodes.get(0);
            for (int i = 0; i < 2; i++) {
                String key = "r" + i;
                lab.outage(a, lab.nodes.get(1), "STOP", key, 30_000);
                long thawed = System.currentTimeMillis();
                lab.resume(a, key, 30_000);
                Thread.sleep(2_000);
                assertThat(a.since(thawed)).noneMatch(e -> e.text().equals("FENCE " + key + " open"));
            }

            // Frozen for less than the failure detection: nobody took over, it goes on.
            long asked = System.currentTimeMillis();
            a.send("hold short");
            a.await(asked, 10_000, t -> t.equals("HOLD short true"), "claim after a rejoin");
            long frozen = lab.signal(a, "STOP");
            Thread.sleep(2_000);
            lab.signal(a, "CONT");
            a.await(frozen, 5_000, t -> t.equals("FENCE short closed"), "fence");
            a.await(frozen, 5_000, t -> t.equals("FENCE short open"), "fence lifted");
        }
    }
}
