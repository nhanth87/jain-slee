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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Asynchronous cache writes that keep their order per key.
 *
 * <p>The SS7 hot path no longer waits for Infinispan replication (ADR 0007, async
 * consistency model): writes are issued with the {@code *Async} cache operations. Two
 * async operations on the same key are not ordered by Infinispan, so a dialog's
 * {@code put} could land after its {@code remove} and leak an entry. Each operation
 * here starts only when the previous one on the same key has completed (successfully
 * or not); different keys proceed in parallel. Nothing blocks the caller: the first
 * operation on an idle key is issued on the calling thread and returns at once, later
 * ones are issued from the completion of their predecessor.
 */
public final class OrderedAsyncWrites {

    private final ConcurrentHashMap<Object, CompletableFuture<?>> tails = new ConcurrentHashMap<>();

    /**
     * Run {@code operation} after every operation previously submitted for {@code key}.
     *
     * @return completes with the operation's result, or exceptionally with its failure
     */
    public <T> CompletableFuture<T> submit(Object key, Supplier<? extends CompletionStage<T>> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        CompletableFuture<?>[] mine = new CompletableFuture<?>[1];
        tails.compute(key, (k, tail) -> {
            CompletableFuture<?> previous = tail == null
                    ? CompletableFuture.completedFuture(null)
                    : tail.handle((v, e) -> null);
            CompletableFuture<T> next = previous.thenCompose(ignored -> start(operation));
            mine[0] = next;
            return next;
        });
        CompletableFuture<?> next = mine[0];
        next.whenComplete((v, e) -> {
            tails.remove(key, next);
            if (e != null) {
                result.completeExceptionally(e instanceof java.util.concurrent.CompletionException c
                        && c.getCause() != null ? c.getCause() : e);
            } else {
                @SuppressWarnings("unchecked")
                T value = (T) v;
                result.complete(value);
            }
        });
        return result;
    }

    /** Keys with an operation still in flight — for tests and diagnostics. */
    public int inFlightKeys() {
        return tails.size();
    }

    private static <T> CompletableFuture<T> start(Supplier<? extends CompletionStage<T>> operation) {
        try {
            return operation.get().toCompletableFuture();
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
