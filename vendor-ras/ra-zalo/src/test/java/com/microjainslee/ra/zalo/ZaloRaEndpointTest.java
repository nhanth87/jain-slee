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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.zalo.command.SendMessageCommand;
import com.microjainslee.ra.zalo.command.SendResult;
import com.microjainslee.ra.zalo.events.ZaloSendResultEvent;
import com.microjainslee.ra.zalo.events.ZaloUpdateEvent;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class ZaloRaEndpointTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "12345689:secret-token-value";
    private static final String SECRET = "webhook-secret-123";
    private static final String TEXT_UPDATE = """
            {"ok":true,"result":{"event_name":"message.text.received","message":{
              "from":{"id":"u1","display_name":"Chuyên viên A","is_bot":false},
              "chat":{"id":"c1","chat_type":"PRIVATE"},
              "text":"/nhan HS-001 đã kiểm tra","message_id":"m9","date":1749632637199}}}""";

    /** One recorded Bot API call. */
    private record Call(String method, JsonNode body) {
    }

    /** Fake Zalo: records calls, answers from a script (default: ok with a message id). */
    private static class FakeZalo implements ZaloTransport {
        final List<Call> calls = new CopyOnWriteArrayList<>();
        final Queue<Object> script = new ConcurrentLinkedQueue<>();
        final AtomicInteger ids = new AtomicInteger();

        @Override
        public Reply post(ZaloConfig cfg, String method, String json, Duration timeout) throws IOException {
            calls.add(new Call(method, JSON.readTree(json)));
            // The getMe probe runs asynchronously at start: never let it consume a scripted reply.
            Object next = method.equals("getMe") ? null : script.poll();
            if (next instanceof IOException e) {
                throw e;
            }
            if (next instanceof Reply r) {
                return r;
            }
            if (method.equals("getUpdates")) {
                return new Reply(200, "{\"ok\":false,\"error_code\":408,\"description\":\"Request timeout\"}");
            }
            if (method.equals("getMe")) {
                return new Reply(200, "{\"ok\":true,\"result\":{\"id\":\"b1\",\"account_name\":\"bot.test\","
                        + "\"account_type\":\"BASIC\"}}");
            }
            return new Reply(200, "{\"ok\":true,\"result\":{\"message_id\":\"m" + ids.incrementAndGet()
                    + "\",\"date\":1}}");
        }

        List<Call> calls(String method) {
            return calls.stream().filter(c -> c.method().equals(method)).toList();
        }
    }

    private static final class RecordingBootstrap implements RaBootstrapPort {
        final List<String> activities = new CopyOnWriteArrayList<>();
        final List<SleeEvent> events = new CopyOnWriteArrayList<>();
        final CountDownLatch fired;

        RecordingBootstrap(int expected) {
            fired = new CountDownLatch(expected);
        }

        @Override
        public ActivityHandle createActivityHandle(String id) {
            activities.add(id);
            return () -> id;
        }

        @Override
        public void fireEvent(SleeEvent e, ActivityHandle h, Address a) {
            events.add(e);
            fired.countDown();
        }
    }

    private ZaloRaEndpoint ra;

    private static ZaloConfig cfg(String token, ZaloConfig.Inbound inbound, int maxConcurrent) {
        return new ZaloConfig("zalo-ra", null, token, inbound, SECRET, Duration.ofSeconds(2), 1, maxConcurrent);
    }

    private ZaloRaEndpoint start(ZaloConfig c, FakeZalo zalo, RaBootstrapPort bp) {
        ra = new ZaloRaEndpoint(c, zalo);
        ra.activate(bp);
        return ra;
    }

    private static SendResult send(ZaloRaEndpoint ra, String text) throws Exception {
        return ra.sendMessage("r1", "c1", text).get(5, TimeUnit.SECONDS);
    }

    @After
    public void tearDown() {
        if (ra != null) {
            ra.deactivate();
        }
    }

    @Test
    public void sendMessagePostsTheBotApiShapeAndReturnsTheMessageId() throws Exception {
        FakeZalo zalo = new FakeZalo();
        start(cfg(TOKEN, ZaloConfig.Inbound.NONE, 4), zalo, new RecordingBootstrap(0));
        SendResult r = send(ra, "Hồ sơ HS-001: cần kiểm tra");
        assertEquals(SendResult.Status.OK, r.status());
        assertEquals(1, r.messageIds().size());
        Call c = zalo.calls("sendMessage").get(0);
        assertEquals("c1", c.body().path("chat_id").asText());
        assertEquals("Hồ sơ HS-001: cần kiểm tra", c.body().path("text").asText());
        assertFalse("plain text sends no parse_mode", c.body().has("parse_mode"));
    }

    @Test
    public void longTextIsSplitIntoPartsOfAtMost2000Characters() throws Exception {
        FakeZalo zalo = new FakeZalo();
        start(cfg(TOKEN, ZaloConfig.Inbound.NONE, 4), zalo, new RecordingBootstrap(0));
        String para = "Điều 1. " + "x".repeat(1500);
        SendResult r = send(ra, para + "\n\n" + para + "\n\n" + para);
        assertEquals(SendResult.Status.OK, r.status());
        List<Call> parts = zalo.calls("sendMessage");
        assertEquals(3, parts.size());
        assertEquals(3, r.messageIds().size());
        for (Call p : parts) {
            assertTrue(p.body().path("text").asText().length() <= 2000);
            assertTrue(p.body().path("text").asText().startsWith("Điều 1."));
        }
    }

    @Test
    public void zaloRefusalIsRejectedWithItsCodeAndTransientFaultIsError() throws Exception {
        FakeZalo zalo = new FakeZalo();
        start(cfg(TOKEN, ZaloConfig.Inbound.NONE, 4), zalo, new RecordingBootstrap(0));
        zalo.script.add(new ZaloTransport.Reply(200,
                "{\"ok\":false,\"error_code\":422,\"description\":\"Bot is not allowed to send to this chat\"}"));
        SendResult r = send(ra, "a");
        assertEquals(SendResult.Status.REJECTED, r.status());
        assertEquals(422, r.errorCode());
        assertTrue(r.error().contains("not allowed"));

        zalo.script.add(new ZaloTransport.Reply(503, "{\"ok\":false,\"error_code\":503,\"description\":\"maintenance\"}"));
        assertEquals(SendResult.Status.ERROR, send(ra, "b").status());

        zalo.script.add(new IOException("sendMessage: ConnectException"));
        SendResult t = send(ra, "c");
        assertEquals(SendResult.Status.ERROR, t.status());
        assertEquals(-1, t.errorCode());
        assertFalse(t.error().contains(TOKEN));
    }

    @Test
    public void quotaExceededIsNotRetriedBlindly() throws Exception {
        FakeZalo zalo = new FakeZalo();
        start(cfg(TOKEN, ZaloConfig.Inbound.NONE, 4), zalo, new RecordingBootstrap(0));
        zalo.script.add(new ZaloTransport.Reply(200, "{\"ok\":false,\"error_code\":429,\"description\":\"quota\"}"));
        SendResult r = send(ra, "a");
        assertEquals(SendResult.Status.REJECTED, r.status());
        assertEquals(ZaloError.QUOTA_EXCEEDED, ZaloError.of(r.errorCode()));
    }

    @Test
    public void withoutTokenEverySendIsNotConfiguredAndNothingIsCalled() throws Exception {
        FakeZalo zalo = new FakeZalo();
        start(cfg("", ZaloConfig.Inbound.POLLING, 4), zalo, new RecordingBootstrap(0));
        assertEquals(SendResult.Status.NOT_CONFIGURED, send(ra, "a").status());
        assertFalse(ra.isEndpointReady());
        Thread.sleep(50);
        assertTrue("no probe, no polling without a token", zalo.calls.isEmpty());
    }

    @Test
    public void probeMakesTheEndpointReadyOnlyAfterZaloAnswers() throws Exception {
        FakeZalo zalo = new FakeZalo();
        start(cfg(TOKEN, ZaloConfig.Inbound.NONE, 4), zalo, new RecordingBootstrap(0));
        long deadline = System.currentTimeMillis() + 3_000;
        while (!ra.isEndpointReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(ra.isEndpointReady());
        assertEquals("bot.test", ra.delegate().botInfo().path("account_name").asText());

        zalo.script.add(new ZaloTransport.Reply(200, "{\"ok\":false,\"error_code\":503,\"description\":\"down\"}"));
        send(ra, "a");
        assertFalse("a transient failure clears readiness", ra.isEndpointReady());
    }

    @Test
    public void eventModeReplyFiresZaloSendResultEventOnTheRequestActivity() throws Exception {
        FakeZalo zalo = new FakeZalo();
        RecordingBootstrap bp = new RecordingBootstrap(1);
        start(cfg(TOKEN, ZaloConfig.Inbound.NONE, 4), zalo, bp);
        ra.sendCommand(new SendMessageCommand("req-7", "c1", "xin chào", null, null));
        assertTrue(bp.fired.await(5, TimeUnit.SECONDS));
        assertTrue(bp.activities.contains("req-7"));
        SleeEvent e = bp.events.stream().filter(x -> x instanceof ZaloSendResultEvent).findFirst().orElseThrow();
        assertTrue(((ZaloSendResultEvent) e).result().ok());
    }

    @Test
    public void concurrencyCapShedsInsteadOfQueueing() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        FakeZalo zalo = new FakeZalo() {
            @Override
            public Reply post(ZaloConfig cfg, String method, String json, Duration timeout) throws IOException {
                if (method.equals("sendMessage")) {
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.post(cfg, method, json, timeout);
            }
        };
        start(cfg(TOKEN, ZaloConfig.Inbound.NONE, 1), zalo, new RecordingBootstrap(0));
        CompletableFuture<SendResult> first = ra.sendMessage("r1", "c1", "a");
        Thread.sleep(50);
        SendResult second = ra.sendMessage("r2", "c1", "b").get(2, TimeUnit.SECONDS);
        assertEquals(SendResult.Status.UNAVAILABLE, second.status());
        release.countDown();
        assertEquals(SendResult.Status.OK, first.get(5, TimeUnit.SECONDS).status());
    }

    @Test
    public void webhookIsFailClosedOnTheSecretAndFiresUpdatesPerChat() throws Exception {
        FakeZalo zalo = new FakeZalo();
        RecordingBootstrap bp = new RecordingBootstrap(1);
        start(cfg(TOKEN, ZaloConfig.Inbound.WEBHOOK, 4), zalo, bp);
        List<ZaloUpdate> seen = new ArrayList<>();
        ra.addListener(seen::add);

        assertEquals(ZaloResourceAdaptor.WebhookOutcome.FORBIDDEN, ra.onWebhook(null, TEXT_UPDATE));
        assertEquals(ZaloResourceAdaptor.WebhookOutcome.FORBIDDEN, ra.onWebhook("wrong-secret-xx", TEXT_UPDATE));
        assertEquals(ZaloResourceAdaptor.WebhookOutcome.BAD_REQUEST, ra.onWebhook(SECRET, "<html>"));
        assertTrue(seen.isEmpty());

        assertEquals(ZaloResourceAdaptor.WebhookOutcome.ACCEPTED, ra.onWebhook(SECRET, TEXT_UPDATE));
        assertTrue(bp.fired.await(2, TimeUnit.SECONDS));
        assertEquals("zalo:c1", bp.activities.get(bp.activities.size() - 1));
        ZaloUpdate u = ((ZaloUpdateEvent) bp.events.get(0)).update();
        assertTrue(u.isText());
        assertEquals("Chuyên viên A", u.message().fromName());
        assertEquals("/nhan HS-001 đã kiểm tra", u.message().text());
        assertEquals(1, seen.size());
    }

    @Test
    public void webhookWithoutAConfiguredSecretRejectsEverything() {
        ZaloConfig c = new ZaloConfig("zalo-ra", null, TOKEN, ZaloConfig.Inbound.WEBHOOK, "", null, 1, 4);
        start(c, new FakeZalo(), new RecordingBootstrap(0));
        assertEquals(ZaloResourceAdaptor.WebhookOutcome.FORBIDDEN, ra.onWebhook("", TEXT_UPDATE));
    }

    @Test
    public void pollingFiresUpdatesAndTreats408AsAnEmptyWait() throws Exception {
        FakeZalo zalo = new FakeZalo();
        RecordingBootstrap bp = new RecordingBootstrap(1);
        AtomicReference<ZaloUpdate> got = new AtomicReference<>();
        ra = new ZaloRaEndpoint(cfg(TOKEN, ZaloConfig.Inbound.POLLING, 4), new ZaloTransport() {
            final AtomicInteger polls = new AtomicInteger();

            @Override
            public Reply post(ZaloConfig cfg, String method, String json, Duration timeout) throws IOException {
                if (method.equals("getUpdates") && polls.incrementAndGet() == 2) {
                    return new Reply(200, TEXT_UPDATE);
                }
                return zalo.post(cfg, method, json, timeout);
            }
        });
        ra.addListener(got::set);
        ra.activate(bp);
        assertTrue(bp.fired.await(5, TimeUnit.SECONDS));
        assertNotNull(got.get());
        assertEquals("c1", got.get().message().chatId());
        assertTrue(zalo.calls("getUpdates").size() >= 1);
    }

    @Test
    public void handlersRouteCommandThenTextThenEventThenFallback() {
        List<String> hits = new ArrayList<>();
        ZaloHandlers h = ZaloHandlers.builder()
                .onCommand("/nhan", (u, args) -> hits.add("cmd:" + args))
                .onText("\\bHS-(\\d+)\\b", (u, m) -> hits.add("text:" + m.group(1)))
                .on(ZaloUpdate.IMAGE, u -> hits.add("image"))
                .otherwise(u -> hits.add("other"))
                .build();
        ZaloUpdate cmd = ZaloUpdate.parseAll(read(TEXT_UPDATE)).get(0);
        assertTrue(h.dispatch(cmd));
        assertTrue(h.dispatch(text("Hồ sơ HS-42 xong")));
        assertTrue(h.dispatch(new ZaloUpdate(ZaloUpdate.IMAGE, cmd.message())));
        assertTrue(h.dispatch(text("/khong-co lệnh này")));
        assertEquals(List.of("cmd:HS-001 đã kiểm tra", "text:42", "image", "other"), hits);
        assertFalse(ZaloHandlers.builder().build().dispatch(text("x")));
    }

    @Test
    public void getUpdatesParsesAnArrayResult() throws Exception {
        FakeZalo zalo = new FakeZalo();
        zalo.script.add(new ZaloTransport.Reply(200, "{\"ok\":true,\"result\":["
                + read(TEXT_UPDATE).get("result") + "," + read(TEXT_UPDATE).get("result") + "]}"));
        ZaloBotApi api = new ZaloBotApi(cfg(TOKEN, ZaloConfig.Inbound.NONE, 1), zalo);
        assertEquals(2, api.getUpdates(1).size());
        assertTrue("408 = no updates, not an error", api.getUpdates(1).isEmpty());
        api.getUpdates(30);
        assertEquals("30", zalo.calls("getUpdates").get(2).body().path("timeout").asText());
    }

    @Test
    public void setWebhookValidatesTheSecretLocally() throws Exception {
        ZaloBotApi api = new ZaloBotApi(cfg(TOKEN, ZaloConfig.Inbound.NONE, 1), new FakeZalo());
        try {
            api.setWebhook("https://example.test/hook", "short");
            fail();
        } catch (ZaloApiException e) {
            assertEquals(400, e.errorCode());
        }
        api.setWebhook("https://example.test/hook", SECRET);
    }

    @Test
    public void tokenNeverLeaksThroughConfigOrTransportErrors() throws Exception {
        ZaloConfig c = new ZaloConfig("zalo-ra", "http://127.0.0.1:1", TOKEN, ZaloConfig.Inbound.NONE, SECRET,
                Duration.ofSeconds(2), 1, 1);
        assertFalse(c.toString().contains(TOKEN));
        assertFalse(c.toString().contains(SECRET));
        try {
            new ZaloBotApi(c, ZaloTransport.jdk(Duration.ofSeconds(1))).getMe();
            fail("port 1 must refuse");
        } catch (ZaloApiException e) {
            assertEquals(-1, e.errorCode());
            assertFalse(e.getMessage(), e.getMessage().contains(TOKEN));
        }
    }

    @Test
    public void chunkerKeepsSurrogatePairsAndPrefersParagraphBreaks() {
        String emoji = "😀".repeat(1500); // 3000 UTF-16 units, no breaks
        for (String part : TextChunker.split(emoji)) {
            assertTrue(part.length() <= 2000);
            assertFalse(Character.isHighSurrogate(part.charAt(part.length() - 1)));
        }
        assertEquals(String.join("", TextChunker.split(emoji)), emoji);
        List<String> paras = TextChunker.split("a".repeat(1200) + "\n\n" + "b".repeat(1200));
        assertEquals(List.of("a".repeat(1200), "b".repeat(1200)), paras);
        assertTrue(TextChunker.split("   ").isEmpty());
    }

    private static JsonNode read(String s) {
        try {
            return JSON.readTree(s);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ZaloUpdate text(String t) {
        return new ZaloUpdate(ZaloUpdate.TEXT, new ZaloMessage("m", "c1", "PRIVATE", "u1", "A", false, t, 0, null));
    }
}
