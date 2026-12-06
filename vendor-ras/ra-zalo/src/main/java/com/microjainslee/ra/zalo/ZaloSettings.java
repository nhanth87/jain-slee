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

import com.microjainslee.ra.zalo.oa.OaSession;
import com.microjainslee.ra.zalo.oa.OaTokenStore;
import com.microjainslee.ra.zalo.oa.OaTokens;
import com.microjainslee.ra.zalo.oa.ZaloOaConfig;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code ra-zalo} configuration read from the host's own configuration — the same
 * {@code application.properties} the application already uses (Quarkus, Spring or a plain file).
 * Accounts and users are declared there, secrets come from environment variables.
 *
 * <pre>
 * # ---- accounts: one Zalo Bot and/or Official Account each = one RA --------------
 * zalo.accounts=tuvan
 * zalo.account.tuvan.ra-name=zalo-ra                       # default: zalo-ra for the first account,
 *                                                          #          zalo-ra-&lt;name&gt; for the others
 * zalo.account.tuvan.bot.token=${ZALO_BOT_TOKEN:}
 * zalo.account.tuvan.bot.inbound=WEBHOOK                   # NONE | POLLING (dev) | WEBHOOK
 * zalo.account.tuvan.bot.webhook-secret=${ZALO_WEBHOOK_SECRET:}
 * zalo.account.tuvan.bot.poll-seconds=30
 * zalo.account.tuvan.timeout-ms=15000
 * zalo.account.tuvan.max-concurrent=8
 * zalo.account.tuvan.oa.app-id=${ZALO_OA_APP_ID:}
 * zalo.account.tuvan.oa.app-secret=${ZALO_OA_APP_SECRET:}
 * zalo.account.tuvan.oa.token-file=/var/lib/tuvan/zalo-oa-tokens.json
 * zalo.account.tuvan.oa.refresh-token=${ZALO_OA_REFRESH_TOKEN:}   # seeds a missing token file
 * zalo.account.tuvan.oa.zns-development=true
 *
 * # ---- users: named recipients -----------------------------------------------
 * zalo.users=chuyen-vien-thue,khach-hang-mau
 * zalo.user.chuyen-vien-thue.channel=BOT                    # BOT | OA | ZNS
 * zalo.user.chuyen-vien-thue.id=${ZALO_CHAT_CHUYEN_VIEN:}   # chat.id / OA user_id / phone
 * zalo.user.chuyen-vien-thue.name=Chuyên viên thuế
 * zalo.user.chuyen-vien-thue.account=tuvan                  # default: first account
 * zalo.user.khach-hang-mau.channel=ZNS
 * zalo.user.khach-hang-mau.id=0912345678
 * zalo.user.khach-hang-mau.zns-template=123456
 * </pre>
 *
 * Every problem is collected and reported at once ({@link IllegalArgumentException}) so a bad
 * file fails the boot instead of the first send. A blank secret is not an error — that account
 * simply answers {@code NOT_CONFIGURED} — but it is logged.
 */
public final class ZaloSettings {

    private static final Logger LOG = LogManager.getLogger(ZaloSettings.class);
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    /** Innermost {@code ${KEY}} / {@code ${KEY:default}} — a default holds no braces, so nesting resolves inside out. */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^{}:]+)(?::([^{}]*))?}");

    /** One account = one RA endpoint. */
    public record Account(String name, ZaloConfig bot, ZaloOaConfig oa, Path tokenFile, String seedRefreshToken) {

        /** Official Account configured (app id + secret). */
        public boolean hasOa() {
            return oa != null && oa.configured();
        }

        @Override
        public String toString() {
            return "Account[" + name + ", " + bot + ", oa=" + (oa == null ? "<none>" : oa) + ", tokenFile=" + tokenFile
                    + "]";
        }
    }

    private final Map<String, Account> accounts;
    private final Map<String, ZaloUser> users;

    private ZaloSettings(Map<String, Account> accounts, Map<String, ZaloUser> users) {
        this.accounts = Map.copyOf(accounts);
        this.users = Map.copyOf(users);
        this.order = List.copyOf(accounts.keySet());
    }

    private final List<String> order;

    // ---- sources ----

    /**
     * From any key lookup — e.g. Quarkus/MicroProfile
     * {@code key -> ConfigProvider.getConfig().getOptionalValue(key, String.class)}, which already
     * expands {@code ${…}}, or Spring {@code key -> Optional.ofNullable(env.getProperty(key))}.
     */
    public static ZaloSettings from(Function<String, Optional<String>> lookup) {
        return parse(lookup);
    }

    /**
     * From a plain {@link Properties} (e.g. the app's {@code application.properties} read by a
     * non-Quarkus host). {@code ${NAME:default}} is expanded from the environment, then from the
     * same properties, then the default — the Quarkus syntax, so one file serves both.
     */
    public static ZaloSettings fromProperties(Properties props, Map<String, String> env) {
        return parse(key -> Optional.ofNullable(props.getProperty(key)).map(v -> expand(v, props, env, 0)));
    }

    /** {@link #fromProperties} over a file, environment = {@link System#getenv()}. */
    public static ZaloSettings load(Path applicationProperties) throws IOException {
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(applicationProperties, StandardCharsets.UTF_8)) {
            p.load(in);
        }
        return fromProperties(p, System.getenv());
    }

    static String expand(String value, Properties props, Map<String, String> env, int depth) {
        if (value == null || depth > 8) {
            return value;
        }
        String current = value;
        for (int pass = 0; pass < 16; pass++) {
            Matcher m = PLACEHOLDER.matcher(current);
            if (!m.find()) {
                return current;
            }
            m.reset();
            StringBuilder out = new StringBuilder();
            while (m.find()) {
                String key = m.group(1).trim();
                String v = env.get(key);
                if (v == null) {
                    String p = props.getProperty(key);
                    v = p == null ? null : expand(p, props, env, depth + 1);
                }
                if (v == null) {
                    v = m.group(2) == null ? "" : m.group(2);
                }
                m.appendReplacement(out, Matcher.quoteReplacement(v));
            }
            m.appendTail(out);
            current = out.toString();
        }
        return current;
    }

    // ---- parsing ----

    private static ZaloSettings parse(Function<String, Optional<String>> lookup) {
        Props r = new Props(lookup);
        Map<String, Account> accounts = new LinkedHashMap<>();
        List<String> names = r.list("zalo.accounts");
        for (int i = 0; i < names.size(); i++) {
            String a = names.get(i);
            if (!NAME.matcher(a).matches()) {
                r.problems.add("zalo.accounts: bad account name '" + a + "' (use a-z, 0-9, - or _)");
                continue;
            }
            String p = "zalo.account." + a + ".";
            String raName = r.str(p + "ra-name", i == 0 ? ZaloConfig.DEFAULT_RA_NAME : ZaloConfig.DEFAULT_RA_NAME + "-" + a);
            Duration timeout = Duration.ofMillis(r.integer(p + "timeout-ms", 15_000));
            ZaloConfig.Inbound inbound = r.enumValue(p + "bot.inbound", ZaloConfig.Inbound.class, ZaloConfig.Inbound.NONE);
            ZaloConfig bot = new ZaloConfig(raName, r.str(p + "bot.base-url", ""), r.str(p + "bot.token", ""), inbound,
                    r.str(p + "bot.webhook-secret", ""), timeout, r.integer(p + "bot.poll-seconds", 30),
                    r.integer(p + "max-concurrent", 8));
            int secretLen = bot.webhookSecret().length();
            if (secretLen > 0 && (secretLen < 8 || secretLen > 256)) {
                r.problems.add(p + "bot.webhook-secret must be 8..256 characters");
            }
            String appId = r.str(p + "oa.app-id", "");
            String appSecret = r.str(p + "oa.app-secret", "");
            ZaloOaConfig oa = appId.isEmpty() && appSecret.isEmpty() ? null
                    : new ZaloOaConfig(appId, appSecret, r.str(p + "oa.oauth-base-url", ""),
                    r.str(p + "oa.openapi-base-url", ""), r.str(p + "oa.business-base-url", ""),
                    r.bool(p + "oa.zns-development", true), timeout);
            String tokenFile = r.str(p + "oa.token-file", "");
            if (oa != null && tokenFile.isEmpty()) {
                r.problems.add(p + "oa.token-file is required with an Official Account: the rotating refresh token "
                        + "must survive a restart");
            }
            if (accounts.values().stream().anyMatch(x -> x.bot().raName().equals(raName))) {
                r.problems.add(p + "ra-name '" + raName + "' is used by another account");
            }
            accounts.put(a, new Account(a, bot, oa, tokenFile.isEmpty() ? null : Path.of(tokenFile),
                    r.str(p + "oa.refresh-token", "")));
        }

        Map<String, ZaloUser> users = new LinkedHashMap<>();
        for (String u : r.list("zalo.users")) {
            if (!NAME.matcher(u).matches()) {
                r.problems.add("zalo.users: bad user alias '" + u + "' (use a-z, 0-9, - or _)");
                continue;
            }
            String p = "zalo.user." + u + ".";
            String account = r.str(p + "account", names.isEmpty() ? "" : names.get(0));
            Account acc = accounts.get(account);
            if (acc == null) {
                r.problems.add(p + "account: no account '" + account + "' in zalo.accounts");
                continue;
            }
            ZaloUser.Channel channel = r.enumValue(p + "channel", ZaloUser.Channel.class, ZaloUser.Channel.BOT);
            String id = r.str(p + "id", "");
            if (channel == ZaloUser.Channel.ZNS && !id.isEmpty()) {
                Optional<String> phone = VnPhone.normalize(id);
                if (phone.isEmpty()) {
                    r.problems.add(p + "id: not a Vietnamese mobile number");
                    continue;
                }
                id = phone.get();
            }
            if (channel != ZaloUser.Channel.BOT && acc.oa() == null) {
                r.problems.add(p + "channel " + channel + " needs zalo.account." + account + ".oa.*");
            }
            if (id.isEmpty()) {
                LOG.warn("[zalo] user '{}' has no id yet — sends to it answer REJECTED", u);
            }
            users.put(u, new ZaloUser(u, account, channel, id, r.str(p + "name", u), r.str(p + "zns-template", "")));
        }
        if (!r.problems.isEmpty()) {
            throw new IllegalArgumentException("ra-zalo configuration invalid:\n  - " + String.join("\n  - ", r.problems));
        }
        ZaloSettings s = new ZaloSettings(accounts, users);
        accounts.values().forEach(a -> LOG.info("[zalo] {}", a));
        return s;
    }

    /** Typed reads that collect problems instead of throwing one at a time. */
    private static final class Props {
        final Function<String, Optional<String>> lookup;
        final List<String> problems = new ArrayList<>();

        Props(Function<String, Optional<String>> lookup) {
            this.lookup = lookup;
        }

        String str(String key, String dflt) {
            return lookup.apply(key).map(String::trim).filter(v -> !v.isEmpty()).orElse(dflt);
        }

        List<String> list(String key) {
            return Arrays.stream(str(key, "").split(",")).map(s -> s.trim().toLowerCase(Locale.ROOT))
                    .filter(s -> !s.isEmpty()).distinct().toList();
        }

        int integer(String key, int dflt) {
            String v = str(key, "");
            if (v.isEmpty()) {
                return dflt;
            }
            try {
                return Integer.parseInt(v);
            } catch (NumberFormatException e) {
                problems.add(key + ": not a number '" + v + "'");
                return dflt;
            }
        }

        boolean bool(String key, boolean dflt) {
            String v = str(key, "");
            return v.isEmpty() ? dflt : Boolean.parseBoolean(v);
        }

        <E extends Enum<E>> E enumValue(String key, Class<E> type, E dflt) {
            String v = str(key, "");
            if (v.isEmpty()) {
                return dflt;
            }
            try {
                return Enum.valueOf(type, v.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                problems.add(key + ": '" + v + "' is not one of " + Arrays.toString(type.getEnumConstants()));
                return dflt;
            }
        }
    }

    // ---- results ----

    /** Accounts in declaration order. */
    public List<Account> accounts() {
        return order.stream().map(accounts::get).toList();
    }

    public Optional<Account> account(String name) {
        return Optional.ofNullable(accounts.get(name));
    }

    public List<ZaloUser> users() {
        return users.values().stream().toList();
    }

    public Optional<ZaloUser> user(String alias) {
        return Optional.ofNullable(alias == null ? null : users.get(alias.toLowerCase(Locale.ROOT)));
    }

    /** Users reached through {@code account}. */
    public Map<String, ZaloUser> usersOf(String account) {
        Map<String, ZaloUser> out = new LinkedHashMap<>();
        users.values().stream().filter(u -> u.account().equals(account)).forEach(u -> out.put(u.alias(), u));
        return out;
    }

    /** One RA per account (JDK transports), ready for {@code container.registerRa(ra, ra)}. */
    public List<ZaloRaEndpoint> endpoints() {
        return endpoints(ZaloTransport.jdk(Duration.ofSeconds(10)), ZaloHttp.jdk(Duration.ofSeconds(10)));
    }

    /** One RA per account over the given transports (tests, proxies). */
    public List<ZaloRaEndpoint> endpoints(ZaloTransport bot, ZaloHttp http) {
        List<ZaloRaEndpoint> out = new ArrayList<>();
        for (Account a : accounts()) {
            OaSession oa = null;
            if (a.oa() != null) {
                OaTokens seed = new OaTokens("", a.seedRefreshToken(), 0);
                OaTokenStore store = a.tokenFile() == null ? OaTokenStore.inMemory(seed)
                        : OaTokenStore.file(a.tokenFile(), seed);
                oa = new OaSession(a.oa(), http, store);
            }
            out.add(new ZaloRaEndpoint(new ZaloResourceAdaptor(a.bot(), bot, oa, usersOf(a.name()))));
        }
        return out;
    }
}
