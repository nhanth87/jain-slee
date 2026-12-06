/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.RaEndpointPort;
import com.microjainslee.ra.zalo.command.SendMessageCommand;
import com.microjainslee.ra.zalo.command.SendResult;
import com.microjainslee.ra.zalo.command.ZaloCommand;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * WRAPPER of {@code ra-zalo} on the 3-port contract: lifecycle and command dispatch only.
 * Transport, polling, webhook verification and result delivery live in the DELEGATE
 * {@link ZaloResourceAdaptor}.
 *
 * <pre>
 * SBB ──ZaloCommand──► sendCommand ──► ZaloResourceAdaptor.execute ──► Bot API
 * Zalo ──getUpdates / webhook──► ZaloUpdateEvent (activity zalo:&lt;chat.id&gt;) ──► SBB
 * </pre>
 */
public final class ZaloRaEndpoint implements RaEndpointPort, RaCommandPort {

    private static final Logger LOG = LogManager.getLogger(ZaloRaEndpoint.class);

    private final ZaloResourceAdaptor delegate;

    public ZaloRaEndpoint(ZaloResourceAdaptor delegate) {
        this.delegate = delegate;
    }

    public ZaloRaEndpoint(ZaloConfig config) {
        this(new ZaloResourceAdaptor(config));
    }

    public ZaloRaEndpoint(ZaloConfig config, ZaloTransport transport) {
        this(new ZaloResourceAdaptor(config, transport));
    }

    /** Bot API plus Official Account / ZNS through {@code oaSession}. */
    public ZaloRaEndpoint(ZaloConfig config, com.microjainslee.ra.zalo.oa.OaSession oaSession) {
        this(new ZaloResourceAdaptor(config, ZaloTransport.jdk(java.time.Duration.ofSeconds(10)), oaSession));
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
        if (!(command instanceof ZaloCommand zc)) {
            LOG.warn("[{}] unknown command {}", getRaName(),
                    command == null ? "null" : command.getClass().getName());
            return;
        }
        delegate.execute(zc);
    }

    /** Convenience for callers outside an SBB: same path as {@link #sendCommand}. */
    public CompletableFuture<SendResult> sendMessage(String reqId, String chatId, String text) {
        CompletableFuture<SendResult> f = new CompletableFuture<>();
        delegate.execute(SendMessageCommand.of(reqId, chatId, text, f));
        return f;
    }

    // ---- inbound ----

    /** Webhook entry for the host's HTTP layer; see {@link ZaloResourceAdaptor#onWebhook}. */
    public ZaloResourceAdaptor.WebhookOutcome onWebhook(String secretHeader, String body) {
        return delegate.onWebhook(secretHeader, body);
    }

    public void addListener(Consumer<ZaloUpdate> listener) {
        delegate.addListener(listener);
    }

    // ---- status primitives (forwarded) ----

    public boolean isConfigured() {
        return delegate.isConfigured();
    }

    public boolean isActive() {
        return delegate.isActive();
    }

    public boolean isEndpointReady() {
        return delegate.isEndpointReady();
    }

    public ZaloBotApi api() {
        return delegate.api();
    }

    public ZaloConfig config() {
        return delegate.config();
    }

    public ZaloResourceAdaptor delegate() {
        return delegate;
    }
}
