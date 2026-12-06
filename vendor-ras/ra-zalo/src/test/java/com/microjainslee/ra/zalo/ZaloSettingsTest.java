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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microjainslee.ra.zalo.command.NotifyUserCommand;
import com.microjainslee.ra.zalo.command.SendResult;
import com.microjainslee.ra.zalo.oa.OaTokenStore;
import com.microjainslee.ra.zalo.oa.OaTokens;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

public class ZaloSettingsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final List<ZaloRaEndpoint> started = new ArrayList<>();

    @After
    public void tearDown() {
        started.forEach(ZaloRaEndpoint::deactivate);
    }

    /** The app's own application.properties, with ra-zalo keys next to the app's keys. */
    private String applicationProperties(Path tokenFile) {
        return """
                quarkus.http.port=8090
                lc.corpus.dir=../../corpus
                # ---- ra-zalo ----
                zalo.accounts=tuvan, noibo
                zalo.account.tuvan.bot.token=${ZALO_BOT_TOKEN:}
                zalo.account.tuvan.bot.inbound=webhook
                zalo.account.tuvan.bot.webhook-secret=${ZALO_WEBHOOK_SECRET:dev-secret-123}
                zalo.account.tuvan.oa.app-id=${ZALO_OA_APP_ID:app-1}
                zalo.account.tuvan.oa.app-secret=${ZALO_OA_APP_SECRET:}
                zalo.account.tuvan.oa.token-file=%s
                zalo.account.tuvan.oa.refresh-token=${ZALO_OA_REFRESH_TOKEN:RT-seed}
                zalo.account.noibo.bot.token=${NOIBO_TOKEN:${ZALO_BOT_TOKEN:}}
                zalo.account.noibo.max-concurrent=2
                zalo.users=chuyen-vien-thue, khach-mau, nhom-noi-bo
                zalo.user.chuyen-vien-thue.id=${ZALO_CHAT_CHUYEN_VIEN:c-77}
                zalo.user.chuyen-vien-thue.name=Chuyên viên thuế
                zalo.user.khach-mau.channel=zns
                zalo.user.khach-mau.id=0912 345 678
                zalo.user.khach-mau.zns-template=tpl-1
                zalo.user.nhom-noi-bo.account=noibo
                zalo.user.nhom-noi-bo.id=g-5
                """.formatted(tokenFile.toString().replace("\\", "/"));
    }

    private static Properties props(String text) throws Exception {
        Properties p = new Properties();
        p.load(new StringReader(text));
        return p;
    }

    @Test
    public void readsAccountsAndUsersFromTheSharedApplicationPropertiesWithEnvExpansion() throws Exception {
        Path tokens = tmp.getRoot().toPath().resolve("oa-tokens.json");
        ZaloSettings s = ZaloSettings.fromProperties(props(applicationProperties(tokens)),
                Map.of("ZALO_BOT_TOKEN", "111:bot", "ZALO_OA_APP_SECRET", "sec-1"));

        assertEquals(2, s.accounts().size());
        ZaloSettings.Account tuvan = s.account("tuvan").orElseThrow();
        assertEquals("zalo-ra", tuvan.bot().raName());
        assertEquals("111:bot", tuvan.bot().token());
        assertEquals(ZaloConfig.Inbound.WEBHOOK, tuvan.bot().inbound());
        assertEquals("dev-secret-123", tuvan.bot().webhookSecret());
        assertTrue(tuvan.hasOa());
        assertEquals("sec-1", tuvan.oa().appSecret());
        assertTrue("ZNS development mode is the safe default", tuvan.oa().znsDevelopment());
        assertEquals(tokens, tuvan.tokenFile());
        assertEquals("RT-seed", tuvan.seedRefreshToken());

        ZaloSettings.Account noibo = s.account("noibo").orElseThrow();
        assertEquals("zalo-ra-noibo", noibo.bot().raName());
        assertEquals("nested placeholder falls back to ZALO_BOT_TOKEN", "111:bot", noibo.bot().token());
        assertEquals(2, noibo.bot().maxConcurrent());
        assertNull(noibo.oa());

        ZaloUser cv = s.user("Chuyen-Vien-Thue").orElseThrow();
        assertEquals(ZaloUser.Channel.BOT, cv.channel());
        assertEquals("c-77", cv.id());
        assertEquals("Chuyên viên thuế", cv.name());
        assertEquals("tuvan", cv.account());
        ZaloUser khach = s.user("khach-mau").orElseThrow();
        assertEquals("84912345678", khach.id());
        assertEquals("0912***678", khach.safeId());
        assertEquals("tpl-1", khach.templateId());
        assertEquals(List.of("nhom-noi-bo"), List.copyOf(s.usersOf("noibo").keySet()));
        assertFalse(tuvan.toString().contains("111:bot"));
        assertFalse(tuvan.toString().contains("sec-1"));
    }

    @Test
    public void quarkusStyleLookupWorksWithoutAnyFileParsing() {
        Map<String, String> cfg = Map.of("zalo.accounts", "a", "zalo.account.a.bot.token", "9:t",
                "zalo.users", "x", "zalo.user.x.id", "c1");
        ZaloSettings s = ZaloSettings.from(k -> Optional.ofNullable(cfg.get(k)));
        assertEquals("9:t", s.accounts().get(0).bot().token());
        assertEquals("c1", s.user("x").orElseThrow().id());
    }

    @Test
    public void everyConfigurationProblemIsReportedAtOnce() throws Exception {
        String bad = """
                zalo.accounts=good, Bad Name
                zalo.account.good.bot.inbound=sometimes
                zalo.account.good.bot.webhook-secret=short
                zalo.account.good.timeout-ms=soon
                zalo.account.good.oa.app-id=app
                zalo.users=u1, u2, u3
                zalo.user.u1.account=missing
                zalo.user.u2.channel=ZNS
                zalo.user.u2.id=024 3812 3456
                zalo.user.u3.channel=fax
                """;
        try {
            ZaloSettings.fromProperties(props(bad), Map.of());
            fail("invalid configuration must fail the boot");
        } catch (IllegalArgumentException e) {
            String m = e.getMessage();
            for (String expected : List.of("bad account name 'bad name'", "bot.inbound: 'sometimes'",
                    "webhook-secret must be 8..256", "timeout-ms: not a number", "oa.token-file is required",
                    "no account 'missing'", "not a Vietnamese mobile number", "'fax' is not one of")) {
                assertTrue("missing: " + expected + "\n" + m, m.contains(expected));
            }
        }
    }

    @Test
    public void emptyConfigurationMeansNoAccountsNotAnError() {
        ZaloSettings s = ZaloSettings.from(k -> Optional.empty());
        assertTrue(s.accounts().isEmpty());
        assertTrue(s.endpoints().isEmpty());
    }

    @Test
    public void tokenFileIsSeededFromConfigurationAndPersistsRotationOwnerOnly() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("state/oa.json");
        OaTokenStore store = OaTokenStore.file(file, new OaTokens("", "RT-seed", 0));
        assertEquals("RT-seed", store.load().refreshToken());
        assertFalse(Files.exists(file));

        store.save(new OaTokens("AT-2", "RT-2", 123L));
        assertTrue(Files.exists(file));
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        }
        OaTokens reread = OaTokenStore.file(file, new OaTokens("", "RT-seed", 0)).load();
        assertEquals(new OaTokens("AT-2", "RT-2", 123L), reread);
        assertEquals("RT-2", new ObjectMapper().readTree(file.toFile()).path("refresh_token").asText());
    }

    @Test
    public void notifyUserSendsOnTheConfiguredChannelOfEachAccount() throws Exception {
        Path tokens = tmp.getRoot().toPath().resolve("oa-tokens.json");
        Files.writeString(tokens, "{\"access_token\":\"AT-1\",\"refresh_token\":\"RT-1\",\"expires_at\":0}");
        ZaloSettings s = ZaloSettings.fromProperties(props(applicationProperties(tokens)),
                Map.of("ZALO_BOT_TOKEN", "111:bot", "ZALO_OA_APP_SECRET", "sec-1"));

        List<String> botCalls = new CopyOnWriteArrayList<>();
        List<String> httpCalls = new CopyOnWriteArrayList<>();
        ZaloTransport bot = (c, method, json, t) -> {
            if (method.equals("sendMessage")) {
                botCalls.add(c.raName() + " " + json);
            }
            return new ZaloTransport.Reply(200, "{\"ok\":true,\"result\":{\"message_id\":\"b1\"}}");
        };
        ZaloHttp http = (url, headers, ct, body, t) -> {
            httpCalls.add(url + " " + body);
            return new ZaloTransport.Reply(200, "{\"error\":0,\"data\":{\"msg_id\":\"z1\"}}");
        };
        List<ZaloRaEndpoint> eps = s.endpoints(bot, http);
        eps.forEach(e -> {
            e.activate(null);
            started.add(e);
        });
        ZaloRaEndpoint tuvan = eps.get(0);
        ZaloRaEndpoint noibo = eps.get(1);

        SendResult r1 = send(tuvan, NotifyUserCommand.text("r1", "chuyen-vien-thue", "Hồ sơ HS-001", new CompletableFuture<>()));
        assertEquals(SendResult.Status.OK, r1.status());
        assertTrue(botCalls.get(0).startsWith("zalo-ra "));
        assertTrue(botCalls.get(0).contains("\"chat_id\":\"c-77\""));

        SendResult r2 = send(tuvan, new NotifyUserCommand("r2", "khach-mau", null, null, Map.of("ma_ho_so", "HS-001"),
                "HS-001", new CompletableFuture<>()));
        assertEquals(SendResult.Status.OK, r2.status());
        assertEquals(List.of("z1"), r2.messageIds());
        String zns = httpCalls.stream().filter(c -> c.contains("/message/template")).findFirst().orElseThrow();
        assertTrue(zns.contains("\"phone\":\"84912345678\""));
        assertTrue("user's default template", zns.contains("\"template_id\":\"tpl-1\""));

        SendResult r3 = send(noibo, NotifyUserCommand.text("r3", "nhom-noi-bo", "báo cáo", new CompletableFuture<>()));
        assertEquals(SendResult.Status.OK, r3.status());
        assertTrue(botCalls.get(1).startsWith("zalo-ra-noibo "));

        SendResult wrongAccount = send(noibo, NotifyUserCommand.text("r4", "chuyen-vien-thue", "x", new CompletableFuture<>()));
        assertEquals("a user is reachable only through its own account", SendResult.Status.REJECTED,
                wrongAccount.status());
        assertEquals(SendResult.Status.REJECTED,
                send(tuvan, NotifyUserCommand.text("r5", "khong-co", "x", new CompletableFuture<>())).status());
    }

    private static SendResult send(ZaloRaEndpoint ra, NotifyUserCommand cmd) throws Exception {
        ra.sendCommand(cmd);
        return cmd.reply().get(5, TimeUnit.SECONDS);
    }

    @Test
    public void webhookAccountWithoutSecretBootsButRejectsCalls() {
        ZaloSettings s = ZaloSettings.from(k -> Optional.ofNullable(Map.of("zalo.accounts", "a",
                "zalo.account.a.bot.token", "1:t", "zalo.account.a.bot.inbound", "WEBHOOK").get(k)));
        ZaloRaEndpoint ra = s.endpoints((c, m, j, t) -> new ZaloTransport.Reply(200, "{\"ok\":true,\"result\":{}}"),
                (u, h, c, b, t) -> new ZaloTransport.Reply(200, "{}")).get(0);
        ra.activate(null);
        started.add(ra);
        assertEquals(ZaloResourceAdaptor.WebhookOutcome.FORBIDDEN, ra.onWebhook("", "{}"));
        assertEquals(Duration.ofSeconds(15), ra.config().timeout());
    }
}
