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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class OrderedAsyncWritesTest {

    @Test
    void aLaterOperationOnTheSameKeyStartsOnlyAfterTheEarlierOneCompleted() throws Exception {
        OrderedAsyncWrites writes = new OrderedAsyncWrites();
        List<String> started = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> put = new CompletableFuture<>();

        writes.submit("dialog-1", () -> {
            started.add("put");
            return put;
        });
        CompletableFuture<Void> remove = writes.submit("dialog-1", () -> {
            started.add("remove");
            return CompletableFuture.completedFuture(null);
        });

        assertThat(started).containsExactly("put");          // remove waits for the put
        put.complete(null);
        remove.get(5, TimeUnit.SECONDS);
        assertThat(started).containsExactly("put", "remove");
        assertThat(writes.inFlightKeys()).isZero();
    }

    @Test
    void aFailedOperationDoesNotBlockTheNextOneButIsReportedToItsCaller() throws Exception {
        OrderedAsyncWrites writes = new OrderedAsyncWrites();
        CompletableFuture<Void> failing = writes.submit("k", () -> CompletableFuture.failedFuture(
                new IllegalStateException("replication timed out")));
        CompletableFuture<String> next = writes.submit("k", () -> CompletableFuture.completedFuture("ok"));

        assertThat(next.get(5, TimeUnit.SECONDS)).isEqualTo("ok");
        assertThat(failing).isCompletedExceptionally();
        assertThat(failing.handle((v, e) -> e).get()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void differentKeysDoNotWaitForEachOther() throws Exception {
        OrderedAsyncWrites writes = new OrderedAsyncWrites();
        CompletableFuture<Void> slow = new CompletableFuture<>();
        writes.submit("a", () -> slow);
        CompletableFuture<String> other = writes.submit("b", () -> CompletableFuture.completedFuture("b"));

        assertThat(other.get(5, TimeUnit.SECONDS)).isEqualTo("b");
        slow.complete(null);
    }
}
