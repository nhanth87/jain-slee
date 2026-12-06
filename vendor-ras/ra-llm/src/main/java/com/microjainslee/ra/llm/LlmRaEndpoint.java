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

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.RaEndpointPort;
import com.microjainslee.ra.llm.command.ChatCompletionCommand;
import com.microjainslee.ra.llm.command.LlmCommand;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * WRAPPER of {@code ra-llm} on the 3-port contract: lifecycle and command dispatch only.
 * Transport, load shedding, circuit breaker and result delivery live in the DELEGATE
 * {@link LlmResourceAdaptor}; the status accessors here forward to it.
 *
 * <pre>
 * SBB ──LlmCommand──► sendCommand ──► LlmResourceAdaptor.execute ──► HTTP
 * </pre>
 */
public final class LlmRaEndpoint implements RaEndpointPort, RaCommandPort {

    private static final Logger LOG = LogManager.getLogger(LlmRaEndpoint.class);

    private final LlmResourceAdaptor delegate;

    public LlmRaEndpoint(LlmResourceAdaptor delegate) {
        this.delegate = delegate;
    }

    public LlmRaEndpoint(LlmConfig config) {
        this(new LlmResourceAdaptor(config));
    }

    public LlmRaEndpoint(LlmConfig config, LlmTransport transport) {
        this(new LlmResourceAdaptor(config, transport));
    }

    // ---- RaEndpointPort ----

    @Override
    public String getRaName() {
        return delegate.config().raName();
    }

    @Override
    public void activate(RaBootstrapPort bootstrapPort) {
        delegate.setBootstrap(bootstrapPort);
        delegate.doConfigure();
        delegate.doStart();
        LOG.info("[{}] activated", getRaName());
    }

    @Override
    public void deactivate() {
        delegate.doStop();
        delegate.setBootstrap(null);
        LOG.info("[{}] deactivated", getRaName());
    }

    // ---- RaCommandPort ----

    @Override
    public void sendCommand(OutboundCommand command) {
        if (!(command instanceof LlmCommand lc)) {
            LOG.warn("[{}] unknown command {}", getRaName(),
                    command == null ? "null" : command.getClass().getName());
            return;
        }
        switch (lc) {
            case ChatCompletionCommand cmd -> delegate.execute(cmd);
        }
    }

    /** Convenience for callers outside an SBB: same path as {@link #sendCommand}. */
    public CompletableFuture<ChatCompletionResult> complete(String reqId, List<ChatMessage> messages) {
        return delegate.complete(reqId, messages);
    }

    // ---- status primitives (forwarded; see LlmResourceAdaptor) ----

    public boolean isConfigured() {
        return delegate.isConfigured();
    }

    public boolean isActive() {
        return delegate.isActive();
    }

    public boolean isEndpointReady() {
        return delegate.isEndpointReady();
    }

    public boolean isCircuitOpen() {
        return delegate.isCircuitOpen();
    }

    public long lastSuccessEpochMs() {
        return delegate.lastSuccessEpochMs();
    }

    public long completedCount() {
        return delegate.completedCount();
    }

    public long failedCount() {
        return delegate.failedCount();
    }

    public long shedCount() {
        return delegate.shedCount();
    }

    public int inFlight() {
        return delegate.inFlight();
    }

    public LlmConfig config() {
        return delegate.config();
    }

    public LlmResourceAdaptor delegate() {
        return delegate;
    }
}
