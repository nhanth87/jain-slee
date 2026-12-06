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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microjainslee.ra.zalo.command.SendResult;
import com.microjainslee.ra.zalo.command.ZnsSendCommand;
import com.microjainslee.ra.zalo.command.OaSendTextCommand;
import com.microjainslee.ra.zalo.oa.OaSession;
import com.microjainslee.ra.zalo.oa.OaTokenStore;
import com.microjainslee.ra.zalo.oa.OaTokens;
import com.microjainslee.ra.zalo.oa.ZaloOaApi;
import com.microjainslee.ra.zalo.oa.ZaloOaConfig;
import com.microjainslee.ra.zalo.zns.ZaloZnsApi;

import org.junit.After;
import org.junit.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

public class ZaloOaZnsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long NOW = 1_800_000_000_000L;

    /** One recorded HTTP call. */
    private record Req(String url, Map<String, String> headers, String contentType, String body) {
    }

    /** Fake openapi / business / oauth hosts: records calls, answers from a script or a default. */
    private static final class FakeHttp implements ZaloHttp {
        final List<Req> calls = new CopyOnWriteArrayList<>();
        final Deque<String> script = new ArrayDeque<>();

        @Override
        public synchronized ZaloTransport.Reply send(String url, Map<String, String> headers, String contentType,
                                                     String body, Duration timeout) {
            calls.add(new Req(url, Map.copyOf(headers), contentType, body));
            String next = script.poll();
            if (next != null) {
                return new ZaloTransport.Reply(200, next);
            }
            if (url.endsWith("/v4/oa/access_token")) {
                return new ZaloTransport.Reply(200,
                        "{\"access_token\":\"AT-new\",\"refresh_token\":\"RT-new\",\"expires_in\":\"90000\"}");
            }
            if (url.contains("/message/template")) {
                return new ZaloTransport.Reply(200, "{\"error\":0,\"message\":\"Success\",\"data\":"
                        + "{\"msg_id\":\"zns-1\",\"sent_time\":\"1\",\"quota\":{\"dailyQuota\":\"500\"}}}");
            }
            return new ZaloTransport.Reply(200,
                    "{\"error\":0,\"message\":\"Success\",\"data\":{\"message_id\":\"oa-1\",\"user_id\":\"u1\"}}");
        }

        List<Req> to(String suffix) {
            return calls.stream().filter(r -> r.url().contains(suffix)).toList();
        }
    }

    private ZaloRaEndpoint ra;

    @After
    public void tearDown() {
        if (ra != null) {
            ra.deactivate();
        }
    }

    private static ZaloOaConfig oaCfg(boolean dev) {
        return new ZaloOaConfig("app-1", "app-secret-xyz", null, null, null, dev, Duration.ofSeconds(2));
    }

    private static OaSession session(FakeHttp http, OaTokenStore store) {
        return new OaSession(oaCfg(true), http, store, () -> NOW);
    }

    private static JsonNode body(Req r) throws Exception {
        return JSON.readTree(r.body());
    }

    @Test
    public void vietnameseMobileNumbersNormaliseTo84AndLandlinesAreRejected() {
        assertEquals(Optional.of("84912345678"), VnPhone.normalize("0912 345 678"));
        assertEquals(Optional.of("84912345678"), VnPhone.normalize("0912.345.678"));
        assertEquals(Optional.of("84912345678"), VnPhone.normalize("+84 912-345-678"));
        assertEquals(Optional.of("84387654321"), VnPhone.normalize("84387654321"));
        assertEquals(Optional.of("84562345678"), VnPhone.normalize("0084562345678"));
        assertTrue("landline", VnPhone.normalize("02438123456").isEmpty());
        assertTrue("old 11-digit mobile", VnPhone.normalize("01689123456").isEmpty());
        assertTrue("too short", VnPhone.normalize("091234567").isEmpty());
        assertTrue(VnPhone.normalize(null).isEmpty());
        assertEquals("0912***678", VnPhone.mask("84912345678"));
    }

    @Test
    public void znsSendsTemplateToTheNormalisedPhoneWithStringValuesInDevelopmentMode() throws Exception {
        FakeHttp http = new FakeHttp();
        ZaloZnsApi zns = new ZaloZnsApi(session(http, OaTokenStore.inMemory(new OaTokens("AT-1", "RT-1", NOW + 3_600_000))));
        JsonNode data = zns.sendTemplate("0912 345 678", "tpl-9", Map.of("ma_ho_so", "HS-001", "ngay", "29/11/2026"),
                "HS-001");
        assertEquals("zns-1", data.path("msg_id").asText());
        Req r = http.to("/message/template").get(0);
        assertEquals("https://business.openapi.zalo.me/message/template", r.url());
        assertEquals("AT-1", r.headers().get("access_token"));
        JsonNode b = body(r);
        assertEquals("84912345678", b.path("phone").asText());
        assertEquals("tpl-9", b.path("template_id").asText());
        assertEquals("HS-001", b.path("template_data").path("ma_ho_so").asText());
        assertTrue(b.path("template_data").path("ngay").isTextual());
        assertEquals("HS-001", b.path("tracking_id").asText());
        assertEquals("development", b.path("mode").asText());
    }

    @Test
    public void znsRejectsANonVietnameseNumberWithoutCallingZalo() {
        FakeHttp http = new FakeHttp();
        ZaloZnsApi zns = new ZaloZnsApi(session(http, OaTokenStore.inMemory(new OaTokens("AT-1", "RT-1", 0))));
        try {
            zns.sendTemplate("02438123456", "tpl-9", Map.of(), null);
            fail();
        } catch (ZaloApiException e) {
            assertEquals(-225, e.errorCode());
        }
        assertTrue(http.calls.isEmpty());
    }

    @Test
    public void expiringAccessTokenIsRefreshedAndTheRotatedPairIsSavedBeforeUse() throws Exception {
        FakeHttp http = new FakeHttp();
        OaTokenStore store = OaTokenStore.inMemory(new OaTokens("AT-old", "RT-old", NOW + 60_000)); // < 5 min left
        new ZaloOaApi(session(http, store)).sendConsultationText("u1", "Xin chào", null);

        Req refresh = http.to("/v4/oa/access_token").get(0);
        assertEquals("https://oauth.zaloapp.com/v4/oa/access_token", refresh.url());
        assertEquals("app-secret-xyz", refresh.headers().get("secret_key"));
        assertEquals("application/x-www-form-urlencoded", refresh.contentType());
        assertTrue(refresh.body().contains("grant_type=refresh_token"));
        assertTrue(refresh.body().contains("refresh_token=RT-old"));
        assertTrue(refresh.body().contains("app_id=app-1"));
        assertFalse("secret travels only as a header", refresh.body().contains("app-secret-xyz"));

        assertEquals(new OaTokens("AT-new", "RT-new", NOW + 90_000_000L), store.load());
        assertEquals("AT-new", http.to("/v3.0/oa/message/cs").get(0).headers().get("access_token"));
    }

    @Test
    public void invalidTokenAnswerRefreshesOnceThenRetriesAndGivesUpAfterThat() throws Exception {
        FakeHttp http = new FakeHttp();
        OaTokenStore store = OaTokenStore.inMemory(new OaTokens("AT-1", "RT-1", 0));
        ZaloOaApi oa = new ZaloOaApi(session(http, store));
        http.script.add("{\"error\":-216,\"message\":\"Access token is invalid\"}");
        JsonNode d = oa.sendConsultationText("u1", "a", null);
        assertEquals("oa-1", d.path("message_id").asText());
        assertEquals(2, http.to("/message/cs").size());
        assertEquals(1, http.to("/access_token").size());

        http.script.add("{\"error\":-216,\"message\":\"Access token is invalid\"}");
        http.script.add("{\"access_token\":\"AT-3\",\"refresh_token\":\"RT-3\",\"expires_in\":90000}");
        http.script.add("{\"error\":-216,\"message\":\"Access token is invalid\"}");
        try {
            oa.sendConsultationText("u1", "b", null);
            fail("second invalid-token answer must surface");
        } catch (ZaloApiException e) {
            assertEquals(-216, e.errorCode());
        }
    }

    @Test
    public void oaConsultationBodyIsRecipientUserIdAndMessageText() throws Exception {
        FakeHttp http = new FakeHttp();
        new ZaloOaApi(session(http, OaTokenStore.inMemory(new OaTokens("AT-1", "RT-1", 0))))
                .sendConsultationText("u-77", "Hồ sơ đã nhận", "m-5");
        Req r = http.to("/v3.0/oa/message/cs").get(0);
        assertEquals("https://openapi.zalo.me/v3.0/oa/message/cs", r.url());
        JsonNode b = body(r);
        assertEquals("u-77", b.path("recipient").path("user_id").asText());
        assertEquals("Hồ sơ đã nhận", b.path("message").path("text").asText());
        assertEquals("m-5", b.path("message").path("quote_message_id").asText());
    }

    @Test
    public void raRoutesOaAndZnsCommandsAndReportsZaloRefusals() throws Exception {
        FakeHttp http = new FakeHttp();
        OaSession s = session(http, OaTokenStore.inMemory(new OaTokens("AT-1", "RT-1", 0)));
        ra = new ZaloRaEndpoint(new ZaloResourceAdaptor(ZaloConfig.of(""), (c, m, j, t) -> {
            throw new java.io.IOException("bot API must not be called");
        }, s));
        ra.activate(null);

        SendResult zns = call(new ZnsSendCommand("r1", "0912345678", "tpl-9", Map.of("a", "b"), "HS-1", new CompletableFuture<>()));
        assertEquals(SendResult.Status.OK, zns.status());
        assertEquals(List.of("zns-1"), zns.messageIds());

        http.script.add("{\"error\":-223,\"message\":\"Quota exceeded\"}");
        SendResult quota = call(new OaSendTextCommand("r2", "u1", "xin chào", new CompletableFuture<>()));
        assertEquals(SendResult.Status.REJECTED, quota.status());
        assertEquals(-223, quota.errorCode());

        SendResult badPhone = call(new ZnsSendCommand("r3", "024 3812 3456", "tpl-9", Map.of(), null, new CompletableFuture<>()));
        assertEquals(SendResult.Status.REJECTED, badPhone.status());
        assertEquals(-225, badPhone.errorCode());

        assertEquals("bot commands still need a bot token", SendResult.Status.NOT_CONFIGURED,
                ra.sendMessage("r4", "c1", "x").get(2, TimeUnit.SECONDS).status());
    }

    @Test
    public void withoutAnOfficialAccountOaAndZnsAreNotConfigured() throws Exception {
        ra = new ZaloRaEndpoint(ZaloConfig.of("123:tok"), (c, m, j, t) -> new ZaloTransport.Reply(200,
                "{\"ok\":true,\"result\":{}}"));
        ra.activate(null);
        assertEquals(SendResult.Status.NOT_CONFIGURED,
                call(new ZnsSendCommand("r1", "0912345678", "t", Map.of(), null, new CompletableFuture<>())).status());
        assertEquals(SendResult.Status.NOT_CONFIGURED,
                call(new OaSendTextCommand("r2", "u1", "x", new CompletableFuture<>())).status());
    }

    @Test
    public void permissionUrlCarriesAppIdRedirectAndPkce() {
        OaSession s = session(new FakeHttp(), OaTokenStore.inMemory(null));
        String u = s.permissionUrl("https://tuvan.example.vn/zalo/callback", "st-1", "chal");
        assertTrue(u.startsWith("https://oauth.zaloapp.com/v4/oa/permission?app_id=app-1"));
        assertTrue(u.contains("redirect_uri=https%3A%2F%2Ftuvan.example.vn%2Fzalo%2Fcallback"));
        assertTrue(u.contains("code_challenge=chal&code_challenge_method=S256"));
        assertFalse(u.contains("app-secret-xyz"));
        assertFalse(oaCfg(true).toString().contains("app-secret-xyz"));
        assertFalse(new OaTokens("AT-x", "RT-x", 0).toString().contains("AT-x"));
    }

    private SendResult call(com.microjainslee.ra.zalo.command.ZaloCommand cmd) throws Exception {
        ra.sendCommand(cmd);
        return cmd.reply().get(5, TimeUnit.SECONDS);
    }
}
