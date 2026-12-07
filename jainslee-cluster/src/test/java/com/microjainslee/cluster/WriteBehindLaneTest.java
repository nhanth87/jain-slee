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

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

/**
 * Dialog state is replicated behind the threads that handle the dialogs: they only mark
 * a key dirty. A key that ends inside the write-behind window costs no cluster write at
 * all; one that lives longer is written once per window with its newest state, and
 * removed when it ends.
 */
class WriteBehindLaneTest {

    /** Records what the lane asks for; the "state" of a key is a version the test bumps. */
    static final class Recorder implements WriteBehindLane.Writer<Integer> {
        final Map<String, Integer> state = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile CountDownLatch writeStarted;
        volatile CountDownLatch letWriteFinish;

        @Override
        public Integer write(String key, Integer written) {
            Integer now = state.get(key);
            calls.add("write " + key + " v" + now + " (was " + written + ")");
            CountDownLatch started = writeStarted;
            if (started != null) {
                started.countDown();
                awaitQuietly(letWriteFinish);
            }
            return now;
        }

        @Override
        public void remove(String key, Integer written) {
            calls.add("remove " + key + " v" + written);
        }
    }

    @Test
    void aKeyThatEndsInsideTheWindowIsNeverWrittenNorRemoved() throws Exception {
        Recorder recorder = new Recorder();
        try (WriteBehindLane<Integer> lane = new WriteBehindLane<>("t", 200, recorder)) {
            recorder.state.put("d1", 1);
            lane.dirty("d1");
            lane.closed("d1");

            Thread.sleep(500);                       // well past the window
            assertThat(recorder.calls).isEmpty();
            assertThat(lane.neverWritten()).isEqualTo(1);
            assertThat(lane.tracked()).isZero();
        }
    }

    @Test
    void changesInsideOneWindowAreWrittenOnceWithTheNewestState() throws Exception {
        Recorder recorder = new Recorder();
        try (WriteBehindLane<Integer> lane = new WriteBehindLane<>("t", 150, recorder)) {
            for (int version = 1; version <= 5; version++) {
                recorder.state.put("d1", version);
                lane.dirty("d1");
            }
            await(() -> lane.writes() == 1);
            Thread.sleep(300);

            assertThat(recorder.calls).containsExactly("write d1 v5 (was null)");
            assertThat(lane.coalesced()).isEqualTo(4);
        }
    }

    @Test
    void aLaterChangeIsWrittenAgainAndGetsWhatWasWrittenBefore() throws Exception {
        Recorder recorder = new Recorder();
        try (WriteBehindLane<Integer> lane = new WriteBehindLane<>("t", 20, recorder)) {
            recorder.state.put("d1", 1);
            lane.dirty("d1");
            await(() -> lane.writes() == 1);
            recorder.state.put("d1", 2);
            lane.dirty("d1");
            await(() -> lane.writes() == 2);

            assertThat(recorder.calls).containsExactly("write d1 v1 (was null)", "write d1 v2 (was 1)");
        }
    }

    @Test
    void aKeyThatEndsAfterItsWriteIsRemovedWithWhatWasWritten() throws Exception {
        Recorder recorder = new Recorder();
        try (WriteBehindLane<Integer> lane = new WriteBehindLane<>("t", 20, recorder)) {
            recorder.state.put("d1", 7);
            lane.dirty("d1");
            await(() -> lane.writes() == 1);
            lane.closed("d1");
            await(() -> lane.removals() == 1);

            assertThat(recorder.calls).containsExactly("write d1 v7 (was null)", "remove d1 v7");
            assertThat(lane.tracked()).isZero();
        }
    }

    @Test
    void aKeyThatEndsWhileItsWriteRunsIsRemovedAfterwards() throws Exception {
        Recorder recorder = new Recorder();
        recorder.writeStarted = new CountDownLatch(1);
        recorder.letWriteFinish = new CountDownLatch(1);
        try (WriteBehindLane<Integer> lane = new WriteBehindLane<>("t", 0, recorder)) {
            recorder.state.put("d1", 3);
            lane.dirty("d1");
            assertThat(recorder.writeStarted.await(5, TimeUnit.SECONDS)).isTrue();
            lane.closed("d1");                       // the write is in progress: nothing recorded as written yet
            recorder.letWriteFinish.countDown();

            await(() -> lane.removals() == 1);
            assertThat(recorder.calls).containsExactly("write d1 v3 (was null)", "remove d1 v3");
        }
    }

    @Test
    void stateTakenOverFromAnotherNodeIsRemovedOnCloseEvenIfNeverWrittenHere() throws Exception {
        Recorder recorder = new Recorder();
        try (WriteBehindLane<Integer> lane = new WriteBehindLane<>("t", 60_000, recorder)) {
            lane.adopt("d9", 42);                    // written by the node this one took over from
            lane.closed("d9");
            await(() -> lane.removals() == 1);

            assertThat(recorder.calls).containsExactly("remove d9 v42");
        }
    }

    @Test
    void aWriterThatHasNothingToWriteLeavesNothingToRemove() throws Exception {
        Recorder recorder = new Recorder();               // no state for the key: write returns null
        try (WriteBehindLane<Integer> lane = new WriteBehindLane<>("t", 0, recorder)) {
            lane.dirty("gone");
            await(() -> recorder.calls.size() == 1);
            lane.closed("gone");
            Thread.sleep(200);

            assertThat(recorder.calls).containsExactly("write gone vnull (was null)");
            assertThat(lane.removals()).isZero();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 10s");
            }
            Thread.sleep(10);
        }
    }
}
