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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.ra.zalo.command.NotifyUserCommand;
import com.microjainslee.ra.zalo.command.OaSendTextCommand;
import com.microjainslee.ra.zalo.command.SendChatActionCommand;
import com.microjainslee.ra.zalo.command.SendMessageCommand;
import com.microjainslee.ra.zalo.command.SendPhotoCommand;
import com.microjainslee.ra.zalo.command.SendResult;
import com.microjainslee.ra.zalo.command.ZaloCommand;
import com.microjainslee.ra.zalo.command.ZnsSendCommand;
import com.microjainslee.ra.zalo.events.ZaloSendResultEvent;
import com.microjainslee.ra.zalo.events.ZaloUpdateEvent;
import com.microjainslee.ra.zalo.oa.OaSession;
import com.microjainslee.ra.zalo.oa.ZaloOaApi;
import com.microjainslee.ra.zalo.zns.ZaloZnsApi;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * DELEGATE of {@code ra-zalo}: owns the Bot API client and every policy around it. The
 * {@link ZaloRaEndpoint} WRAPPER only drives the lifecycle and dispatches here.
 *
 * <pre>
 * outbound  ZaloRaEndpoint.sendCommand ──► execute ──virtual thread──► ZaloBotApi ──► Zalo
 *              ◄── reply future  OR  ZaloSendResultEvent ──┘
 * inbound   getUpdates loop (POLLING)  ─┐
 *           onWebhook(secret, body)     ─┴─► ZaloUpdateEvent on activity zalo:&lt;chat.id&gt;
 * </pre>
 *
 * <ul>
 *   <li><b>Never throws, never hangs.</b> Every command ends in exactly one {@link SendResult}.</li>
 *   <li><b>Load shedding, not queueing</b> beyond {@link ZaloConfig#maxConcurrent()}.</li>
 *   <li><b>Fail-closed webhook.</b> No configured secret, or a wrong one, rejects the call.</li>
 *   <li><b>Link status truth.</b> {@link #isEndpointReady()} is true only after Zalo accepted a
 *       real call (the getMe probe at start or a later send) and nothing failed since.</li>
 * </ul>
 */
public final class ZaloResourceAdaptor {

    private static final Logger LOG = LogManager.getLogger(ZaloResourceAdaptor.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Outcome of one webhook call, mapped to an HTTP status by the host. */
    public enum WebhookOutcome {
        /** 200 — updates fired. */
        ACCEPTED(200),
        /** 403 — secret missing, wrong, or none configured. */
        FORBIDDEN(403),
        /** 400 — body is not a Zalo update. */
        BAD_REQUEST(400),
        /** 503 — RA inactive. */
        UNAVAILABLE(503);

        private final int httpStatus;

        WebhookOutcome(int httpStatus) {
            this.httpStatus = httpStatus;
        }

        public int httpStatus() {
            return httpStatus;
        }
    }

    private final ZaloConfig config;
    private final ZaloBotApi api;
    private final ZaloOaApi oa;
    private final ZaloZnsApi zns;
    private final java.util.Map<String, ZaloUser> users;
    private final Semaphore permits;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicLong lastSuccessAt = new AtomicLong();
    private final AtomicLong lastFailureAt = new AtomicLong();
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong shed = new AtomicLong();
    private final AtomicLong received = new AtomicLong();
    private final AtomicReference<JsonNode> botInfo = new AtomicReference<>();
    private final List<Consumer<ZaloUpdate>> listeners = new CopyOnWriteArrayList<>();
    private volatile ExecutorService executor;
    private volatile RaBootstrapPort bootstrap;
    private volatile Thread poller;

    public ZaloResourceAdaptor(ZaloConfig config, ZaloTransport transport) {
        this(config, transport, null);
    }

    /**
     * @param oaSession Official Account session for OA / ZNS commands, or null (Bot API only)
     */
    public ZaloResourceAdaptor(ZaloConfig config, ZaloTransport transport, OaSession oaSession) {
        this(config, transport, oaSession, java.util.Map.of());
    }

    /**
     * @param users named recipients of this account ({@link ZaloSettings}), addressed by
     *              {@link NotifyUserCommand}
     */
    public ZaloResourceAdaptor(ZaloConfig config, ZaloTransport transport, OaSession oaSession,
                               java.util.Map<String, ZaloUser> users) {
        this.users = java.util.Map.copyOf(users);
        this.config = config;
        this.api = new ZaloBotApi(config, transport);
        this.oa = oaSession == null ? null : new ZaloOaApi(oaSession);
        this.zns = oaSession == null ? null : new ZaloZnsApi(oaSession);
        this.permits = new Semaphore(config.maxConcurrent());
    }

    public ZaloResourceAdaptor(ZaloConfig config) {
        this(config, ZaloTransport.jdk(java.time.Duration.ofSeconds(10)));
    }

    // ---- lifecycle (driven by ZaloRaEndpoint) ----

    void setBootstrap(RaBootstrapPort bootstrapPort) {
        this.bootstrap = bootstrapPort;
    }

    void doConfigure() {
        LOG.info("[{}] configured — {} ({})", config.raName(), config,
                config.configured() ? "will call out" : "NOT CONFIGURED: every send answers NOT_CONFIGURED");
        if (config.inbound() == ZaloConfig.Inbound.WEBHOOK && config.webhookSecret().length() < 8) {
            LOG.warn("[{}] inbound=WEBHOOK without a secret of >= 8 chars: every webhook call will be rejected",
                    config.raName());
        }
    }

    void doStart() {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        active.set(true);
        if (config.configured()) {
            executor.submit(this::probe);
            if (config.inbound() == ZaloConfig.Inbound.POLLING) {
                poller = Thread.ofVirtual().name(config.raName() + "-poll").start(this::pollLoop);
            }
        }
        LOG.info("[{}] started (inbound={})", config.raName(), config.inbound());
    }

    void doStop() {
        active.set(false);
        Thread p = poller;
        poller = null;
        if (p != null) {
            p.interrupt();
        }
        ExecutorService ex = executor;
        executor = null;
        if (ex != null) {
            ex.shutdownNow();
        }
        LOG.info("[{}] stopped (sent={} failed={} shed={} received={})", config.raName(), sent.get(), failed.get(),
                shed.get(), received.get());
    }

    /** getMe once at start: the only proof the token is real before the first send. */
    private void probe() {
        try {
            JsonNode me = api.getMe();
            botInfo.set(me);
            success();
            LOG.info("[{}] bot {} ({}) reachable", config.raName(), me.path("account_name").asText("?"),
                    me.path("account_type").asText("?"));
        } catch (ZaloApiException e) {
            failure();
            LOG.warn("[{}] getMe probe failed: error_code={} {}", config.raName(), e.errorCode(), e.description());
        }
    }

    // ---- outbound ----

    /** Runs one command; its result is delivered exactly once (reply future or event). */
    void execute(ZaloCommand cmd) {
        if (cmd instanceof NotifyUserCommand n) {
            ZaloUser u = users.get(n.chatId() == null ? "" : n.chatId().toLowerCase(java.util.Locale.ROOT));
            if (u == null || u.id().isEmpty()) {
                deliver(cmd, SendResult.failure(cmd.reqId(), SendResult.Status.REJECTED, 0,
                        u == null ? "unknown user '" + n.chatId() + "' on " + config.raName() : "user has no id configured",
                        0));
                return;
            }
        }
        boolean oaChannel = cmd instanceof OaSendTextCommand || cmd instanceof ZnsSendCommand
                || cmd instanceof NotifyUserCommand n2 && users.get(n2.chatId().toLowerCase(java.util.Locale.ROOT))
                        .channel() != ZaloUser.Channel.BOT;
        boolean usable = oaChannel ? oa != null && oa.session().config().configured() : config.configured();
        if (!usable) {
            deliver(cmd, SendResult.failure(cmd.reqId(), SendResult.Status.NOT_CONFIGURED, 0,
                    oaChannel ? "no Official Account configured" : "no bot token configured", 0));
            return;
        }
        ExecutorService ex = executor;
        if (!active.get() || ex == null) {
            shed.incrementAndGet();
            deliver(cmd, SendResult.failure(cmd.reqId(), SendResult.Status.UNAVAILABLE, 0, "RA inactive", 0));
            return;
        }
        if (!permits.tryAcquire()) {
            shed.incrementAndGet();
            deliver(cmd, SendResult.failure(cmd.reqId(), SendResult.Status.UNAVAILABLE, 0,
                    "concurrency cap " + config.maxConcurrent() + " reached", 0));
            return;
        }
        try {
            ex.submit(() -> {
                SendResult r;
                try {
                    r = run(cmd);
                } catch (RuntimeException e) {
                    r = SendResult.failure(cmd.reqId(), SendResult.Status.ERROR, -1, e.toString(), 0);
                } finally {
                    permits.release();
                }
                deliver(cmd, r);
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            permits.release();
            shed.incrementAndGet();
            deliver(cmd, SendResult.failure(cmd.reqId(), SendResult.Status.UNAVAILABLE, 0, "RA stopping", 0));
        }
    }

    private SendResult run(ZaloCommand cmd) {
        long start = System.nanoTime();
        List<String> ids = new ArrayList<>();
        try {
            switch (cmd) {
                case SendMessageCommand m -> {
                    List<String> parts = TextChunker.split(m.text());
                    if (parts.isEmpty()) {
                        return SendResult.failure(cmd.reqId(), SendResult.Status.REJECTED, 400, "empty text",
                                elapsed(start));
                    }
                    for (String part : parts) {
                        ids.add(api.sendMessage(m.chatId(), part, m.parseMode(), null).path("message_id").asText(""));
                    }
                }
                case SendPhotoCommand p ->
                        ids.add(api.sendPhoto(p.chatId(), p.photoUrl(), p.caption()).path("message_id").asText(""));
                case SendChatActionCommand a -> api.sendChatAction(a.chatId(), a.action());
                case OaSendTextCommand o -> {
                    List<String> parts = TextChunker.split(o.text());
                    if (parts.isEmpty()) {
                        return SendResult.failure(cmd.reqId(), SendResult.Status.REJECTED, -201, "empty text",
                                elapsed(start));
                    }
                    for (String part : parts) {
                        ids.add(oa.sendConsultationText(o.chatId(), part, null).path("message_id").asText(""));
                    }
                }
                case ZnsSendCommand z -> ids.add(zns.sendTemplate(z.chatId(), z.templateId(), z.templateData(),
                        z.trackingId()).path("msg_id").asText(""));
                case NotifyUserCommand n -> {
                    ZaloUser u = users.get(n.chatId().toLowerCase(java.util.Locale.ROOT));
                    if (u.channel() == ZaloUser.Channel.ZNS) {
                        String tpl = n.templateId() == null || n.templateId().isBlank() ? u.templateId() : n.templateId();
                        ids.add(zns.sendTemplate(u.id(), tpl, n.templateData(), n.trackingId()).path("msg_id").asText(""));
                    } else {
                        List<String> parts = TextChunker.split(n.text());
                        if (parts.isEmpty()) {
                            return SendResult.failure(cmd.reqId(), SendResult.Status.REJECTED, 400, "empty text",
                                    elapsed(start));
                        }
                        for (String part : parts) {
                            JsonNode r = u.channel() == ZaloUser.Channel.OA
                                    ? oa.sendConsultationText(u.id(), part, null) : api.sendMessage(u.id(), part);
                            ids.add(r.path("message_id").asText(""));
                        }
                    }
                }
            }
            success();
            sent.incrementAndGet();
            return new SendResult(cmd.reqId(), SendResult.Status.OK, ids, 0, "", elapsed(start));
        } catch (ZaloApiException e) {
            failed.incrementAndGet();
            boolean transientError = e.errorCode() < 0 ? e.errorCode() == -1 : e.error().isTransient();
            if (transientError) {
                failure();
            }
            LOG.warn("[{}] {} {} → chat {} failed: error_code={} {} (sent {} part(s) first)", config.raName(),
                    e.method(), cmd.reqId(), cmd.chatId(), e.errorCode(), e.description(), ids.size());
            return new SendResult(cmd.reqId(), transientError ? SendResult.Status.ERROR : SendResult.Status.REJECTED,
                    ids, e.errorCode(), e.description(), elapsed(start));
        }
    }

    private void deliver(ZaloCommand cmd, SendResult r) {
        CompletableFuture<SendResult> f = cmd.reply();
        if (f != null) {
            f.complete(r);
            return;
        }
        fire(cmd.reqId(), new ZaloSendResultEvent(r));
    }

    // ---- inbound ----

    private void pollLoop() {
        long backoffMs = 1_000;
        while (active.get() && !Thread.currentThread().isInterrupted()) {
            try {
                List<ZaloUpdate> updates = api.getUpdates(config.pollSeconds());
                success();
                backoffMs = 1_000;
                updates.forEach(this::dispatch);
            } catch (ZaloApiException e) {
                if (!active.get()) {
                    return;
                }
                failure();
                LOG.warn("[{}] getUpdates failed: error_code={} {} — retry in {} ms{}", config.raName(),
                        e.errorCode(), e.description(), backoffMs,
                        e.error() == ZaloError.UNAUTHORIZED ? " (check the token)" : "");
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    return;
                }
                backoffMs = Math.min(backoffMs * 2, 60_000);
            }
        }
    }

    /**
     * One webhook call from Zalo. The host's HTTP layer passes the
     * {@code X-Bot-Api-Secret-Token} header and the raw body, and answers with
     * {@link WebhookOutcome#httpStatus()}.
     */
    public WebhookOutcome onWebhook(String secretHeader, String body) {
        if (!active.get()) {
            return WebhookOutcome.UNAVAILABLE;
        }
        if (!secretMatches(config.webhookSecret(), secretHeader)) {
            LOG.warn("[{}] webhook call rejected: bad or missing secret token", config.raName());
            return WebhookOutcome.FORBIDDEN;
        }
        List<ZaloUpdate> updates;
        try {
            updates = ZaloUpdate.parseAll(JSON.readTree(body == null ? "" : body));
        } catch (java.io.IOException | RuntimeException e) {
            return WebhookOutcome.BAD_REQUEST;
        }
        updates.forEach(this::dispatch);
        return WebhookOutcome.ACCEPTED;
    }

    /** Constant-time; an unset expected secret (fewer than 8 chars) never matches. */
    static boolean secretMatches(String expected, String given) {
        if (expected == null || expected.length() < 8 || given == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    private void dispatch(ZaloUpdate u) {
        received.incrementAndGet();
        for (Consumer<ZaloUpdate> l : listeners) {
            try {
                l.accept(u);
            } catch (RuntimeException e) {
                LOG.warn("[{}] update listener failed: {}", config.raName(), e.toString());
            }
        }
        fire(ZaloUpdateEvent.activityName(u.message().chatId()), new ZaloUpdateEvent(u));
    }

    private void fire(String activity, com.microjainslee.api.SleeEvent event) {
        RaBootstrapPort bp = bootstrap;
        if (bp == null) {
            return;
        }
        try {
            ActivityHandle h = bp.createActivityHandle(activity);
            bp.fireEvent(event, h, null);
        } catch (RuntimeException e) {
            LOG.warn("[{}] fireEvent on {} failed: {}", config.raName(), activity, e.toString());
        }
    }

    /** In-process subscribers (hosts that do not route updates through an SBB). */
    public void addListener(Consumer<ZaloUpdate> listener) {
        listeners.add(listener);
    }

    // ---- status primitives (link status truth) ----

    private void success() {
        lastSuccessAt.set(System.currentTimeMillis());
    }

    private void failure() {
        lastFailureAt.set(System.currentTimeMillis());
    }

    private static long elapsed(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    public boolean isConfigured() {
        return config.configured();
    }

    /** RA lifecycle only — NOT Zalo reachability. */
    public boolean isActive() {
        return active.get();
    }

    /** True only when Zalo accepted the most recent real call. */
    public boolean isEndpointReady() {
        return active.get() && config.configured() && lastSuccessAt.get() > 0
                && lastSuccessAt.get() >= lastFailureAt.get();
    }

    /** getMe result once the probe succeeded, else null. */
    public JsonNode botInfo() {
        return botInfo.get();
    }

    public long sentCount() {
        return sent.get();
    }

    public long failedCount() {
        return failed.get();
    }

    public long shedCount() {
        return shed.get();
    }

    public long receivedCount() {
        return received.get();
    }

    public ZaloBotApi api() {
        return api;
    }

    /** Official Account message API, or null when no OA is configured. */
    public ZaloOaApi oa() {
        return oa;
    }

    /** Named recipients of this account. */
    public java.util.Map<String, ZaloUser> users() {
        return users;
    }

    /** ZNS API, or null when no OA is configured. */
    public ZaloZnsApi zns() {
        return zns;
    }

    public ZaloConfig config() {
        return config;
    }
}
