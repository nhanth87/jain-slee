/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.llm;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.ra.llm.command.ChatCompletionCommand;
import com.microjainslee.ra.llm.events.ChatCompletionEvent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DELEGATE of {@code ra-llm}: owns the HTTP transport and every policy around it. The
 * {@link LlmRaEndpoint} WRAPPER only drives the lifecycle and dispatches commands here.
 *
 * <pre>
 * LlmRaEndpoint.sendCommand ──► execute ──virtual thread──► LlmTransport (HTTP)
 *      ◄── reply future  OR  ChatCompletionEvent via RaBootstrapPort.fireEvent ──┘
 * </pre>
 *
 * <ul>
 *   <li><b>Never throws, never hangs.</b> Every command ends in exactly one
 *       {@link ChatCompletionResult}; the budget is {@link LlmConfig#timeout()} enforced
 *       both on the HTTP request and on the call future.</li>
 *   <li><b>Load shedding, not queueing.</b> Beyond {@link LlmConfig#maxConcurrent()} in-flight
 *       calls the command is answered {@code UNAVAILABLE} at once.</li>
 *   <li><b>Circuit breaker.</b> After {@link LlmConfig#circuitOpenAfter()} consecutive
 *       failures calls are shed for {@link LlmConfig#circuitRetry()}, then one trial call
 *       half-opens it.</li>
 *   <li><b>Link status truth.</b> {@link #isEndpointReady()} is true only when the last real
 *       call succeeded — RA activation alone proves nothing about the endpoint.</li>
 * </ul>
 */
public final class LlmResourceAdaptor {

    private static final Logger LOG = LogManager.getLogger(LlmResourceAdaptor.class);

    private final LlmConfig config;
    private final LlmTransport transport;
    private final Semaphore permits;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong lastFailureAt = new AtomicLong();
    private final AtomicLong lastSuccessAt = new AtomicLong();
    private final AtomicBoolean trialInFlight = new AtomicBoolean(false);
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong shed = new AtomicLong();
    private volatile ExecutorService executor;
    private volatile RaBootstrapPort bootstrap;

    public LlmResourceAdaptor(LlmConfig config) {
        this(config, LlmTransport.jdk(Duration.ofSeconds(10)));
    }

    public LlmResourceAdaptor(LlmConfig config, LlmTransport transport) {
        this.config = config;
        this.transport = transport;
        this.permits = new Semaphore(config.maxConcurrent());
    }

    // ---- lifecycle (driven by LlmRaEndpoint) ----

    void setBootstrap(RaBootstrapPort bootstrapPort) {
        this.bootstrap = bootstrapPort;
    }

    void doConfigure() {
        LOG.info("[{}] configured — {} ({})", config.raName(), config,
                config.configured() ? "will call out" : "NOT CONFIGURED: every command answers NOT_CONFIGURED");
    }

    void doStart() {
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        active.set(true);
        LOG.info("[{}] started", config.raName());
    }

    void doStop() {
        active.set(false);
        ExecutorService ex = executor;
        executor = null;
        if (ex != null) {
            ex.shutdownNow();
        }
        LOG.info("[{}] stopped (completed={} failed={} shed={})", config.raName(), completed.get(),
                failed.get(), shed.get());
    }

    /** Convenience for callers outside an SBB: same path as {@link LlmRaEndpoint#sendCommand}. */
    public CompletableFuture<ChatCompletionResult> complete(String reqId, java.util.List<ChatMessage> messages) {
        CompletableFuture<ChatCompletionResult> f = new CompletableFuture<>();
        execute(ChatCompletionCommand.of(reqId, messages, f));
        return f;
    }

    /** Runs one command; its result is delivered exactly once (reply future or event). */
    void execute(ChatCompletionCommand cmd) {
        if (!config.configured()) {
            deliver(cmd, ChatCompletionResult.failure(cmd.reqId(), ChatCompletionResult.Status.NOT_CONFIGURED,
                    "no base URL / model configured", 0));
            return;
        }
        ExecutorService ex = executor;
        if (!active.get() || ex == null) {
            shed.incrementAndGet();
            deliver(cmd, ChatCompletionResult.failure(cmd.reqId(), ChatCompletionResult.Status.UNAVAILABLE,
                    "RA inactive", 0));
            return;
        }
        boolean trial = false;
        if (circuitOpen()) {
            if (!retryWindowElapsed() || !trialInFlight.compareAndSet(false, true)) {
                shed.incrementAndGet();
                deliver(cmd, ChatCompletionResult.failure(cmd.reqId(), ChatCompletionResult.Status.UNAVAILABLE,
                        "circuit open", 0));
                return;
            }
            trial = true;
        }
        if (!permits.tryAcquire()) {
            if (trial) {
                trialInFlight.set(false);
            }
            shed.incrementAndGet();
            deliver(cmd, ChatCompletionResult.failure(cmd.reqId(), ChatCompletionResult.Status.UNAVAILABLE,
                    "concurrency cap " + config.maxConcurrent() + " reached", 0));
            return;
        }
        final boolean isTrial = trial;
        long start = System.nanoTime();
        CompletableFuture<ChatCompletionResult> call = CompletableFuture.supplyAsync(() -> call(cmd, start), ex)
                .orTimeout(config.timeout().toMillis() + 250, TimeUnit.MILLISECONDS)
                .exceptionally(t -> {
                    Throwable c = t instanceof java.util.concurrent.CompletionException && t.getCause() != null
                            ? t.getCause() : t;
                    ChatCompletionResult.Status st = c instanceof TimeoutException
                            ? ChatCompletionResult.Status.TIMEOUT : ChatCompletionResult.Status.ERROR;
                    return ChatCompletionResult.failure(cmd.reqId(), st, c.toString(), elapsed(start));
                });
        call.whenComplete((r, t) -> {
            permits.release();
            if (isTrial) {
                trialInFlight.set(false);
            }
            record(r);
            deliver(cmd, r);
        });
    }

    private ChatCompletionResult call(ChatCompletionCommand cmd, long start) {
        double temp = cmd.temperature() != null ? cmd.temperature() : config.temperature();
        int max = cmd.maxTokens() != null ? cmd.maxTokens() : config.maxTokens();
        String body = OpenAiChatCodec.request(config.model(), cmd.messages(), temp, max);
        try {
            OpenAiChatCodec.Parsed p = OpenAiChatCodec.response(transport.post(config, body));
            return new ChatCompletionResult(cmd.reqId(), ChatCompletionResult.Status.OK, p.content(), p.model(),
                    p.finishReason(), p.promptTokens(), p.completionTokens(), elapsed(start), "");
        } catch (HttpTimeoutException e) {
            return ChatCompletionResult.failure(cmd.reqId(), ChatCompletionResult.Status.TIMEOUT, e.getMessage(),
                    elapsed(start));
        } catch (IOException e) {
            return ChatCompletionResult.failure(cmd.reqId(), ChatCompletionResult.Status.ERROR, e.getMessage(),
                    elapsed(start));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ChatCompletionResult.failure(cmd.reqId(), ChatCompletionResult.Status.UNAVAILABLE, "interrupted",
                    elapsed(start));
        }
    }

    private void record(ChatCompletionResult r) {
        if (r.ok()) {
            completed.incrementAndGet();
            consecutiveFailures.set(0);
            lastSuccessAt.set(System.currentTimeMillis());
        } else if (r.status() == ChatCompletionResult.Status.ERROR || r.status() == ChatCompletionResult.Status.TIMEOUT) {
            failed.incrementAndGet();
            int n = consecutiveFailures.incrementAndGet();
            lastFailureAt.set(System.currentTimeMillis());
            LOG.warn("[{}] call {} failed ({} consecutive): {} {}", config.raName(), r.reqId(), n, r.status(),
                    r.error());
        }
    }

    private void deliver(ChatCompletionCommand cmd, ChatCompletionResult r) {
        if (cmd.reply() != null) {
            cmd.reply().complete(r);
            return;
        }
        RaBootstrapPort bp = bootstrap;
        if (bp == null) {
            LOG.warn("[{}] event-mode result for {} dropped: RA inactive", config.raName(), cmd.reqId());
            return;
        }
        try {
            ActivityHandle h = bp.createActivityHandle(cmd.reqId());
            bp.fireEvent(new ChatCompletionEvent(r), h, null);
        } catch (RuntimeException e) {
            LOG.warn("[{}] fireEvent for {} failed: {}", config.raName(), cmd.reqId(), e.toString());
        }
    }

    private static long elapsed(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private boolean circuitOpen() {
        return consecutiveFailures.get() >= config.circuitOpenAfter();
    }

    private boolean retryWindowElapsed() {
        return System.currentTimeMillis() - lastFailureAt.get() >= config.circuitRetry().toMillis();
    }

    // ---- status primitives (link status truth) ----

    /** Base URL and model are set. Says nothing about reachability. */
    public boolean isConfigured() {
        return config.configured();
    }

    /** RA lifecycle only — NOT endpoint health. */
    public boolean isActive() {
        return active.get();
    }

    /** True only when the most recent real call succeeded and the circuit is closed. */
    public boolean isEndpointReady() {
        return active.get() && config.configured() && !circuitOpen()
                && lastSuccessAt.get() > 0 && lastSuccessAt.get() >= lastFailureAt.get();
    }

    public boolean isCircuitOpen() {
        return circuitOpen();
    }

    public long lastSuccessEpochMs() {
        return lastSuccessAt.get();
    }

    public long completedCount() {
        return completed.get();
    }

    public long failedCount() {
        return failed.get();
    }

    public long shedCount() {
        return shed.get();
    }

    public int inFlight() {
        return config.maxConcurrent() - permits.availablePermits();
    }

    public LlmConfig config() {
        return config;
    }
}
