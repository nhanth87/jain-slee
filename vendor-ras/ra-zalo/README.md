# ra-zalo — Zalo RA for micro-jainslee

`ra-zalo` connects micro-jainslee to the three Zalo channels used by businesses in Vietnam. It
follows the standard 3-port RA layout: `ZaloRaEndpoint` (WRAPPER), `ZaloResourceAdaptor`
(DELEGATE) and a sealed `ZaloCommand`. It depends only on the JDK `HttpClient` and Jackson.

| Channel | API | Reaches | Cost | Use for |
|---|---|---|---|---|
| **Zalo Bot** | `bot-api.zaloplatforms.com/bot<TOKEN>/<method>` | anyone who messaged the bot | Basic plan is free: 3 bots, 50 users per bot, 3,000 msgs/month | staff / group notifications, two-way chat |
| **Official Account (OA) v3** | `openapi.zalo.me/v3.0/oa/message/cs` | OA followers (`user_id`) | free within 48 h of the user's last interaction, quota after that | customer care replies |
| **ZNS** | `business.openapi.zalo.me/message/template` | any **phone number** that uses Zalo, no prior chat needed | paid per message, approved templates only | OTP, case-status, appointment notices |

## Using it from an SBB

```java
@InjectRa(name = "zalo-ra") RaCommandPort zalo;

// Bot: text longer than 2000 characters is split automatically
zalo.sendCommand(SendMessageCommand.of(reqId, chatId, "Hồ sơ HS-001 cần kiểm tra", reply));
// OA follower
zalo.sendCommand(new OaSendTextCommand(reqId, oaUserId, "Chúng tôi đã nhận hồ sơ", reply));
// ZNS by phone; accepts 0912…, +84…, 84… and normalises to 84xxxxxxxxx
zalo.sendCommand(new ZnsSendCommand(reqId, "0912 345 678", templateId,
        Map.of("ma_ho_so", "HS-001"), "HS-001", reply));
```

Each command produces exactly one `SendResult`. It is delivered either on the `reply` future or,
when `reply == null`, as a `ZaloSendResultEvent` on activity `reqId`. A `SendResult` never
throws and never hangs. Its status is one of:

- `OK`
- `NOT_CONFIGURED`
- `UNAVAILABLE` (load was shed)
- `REJECTED`: Zalo refused the request (bad chat, quota, content). Fix the request; do not retry.
- `ERROR`: transport or Zalo-side fault. Can be retried.

The RA never retries a send on its own, so a message is never delivered twice.

Inbound Bot updates arrive as `ZaloUpdateEvent` on activity `zalo:<chat.id>`. They come from
`getUpdates` when `inbound=POLLING` (dev), or from `onWebhook(secretHeader, body)` when
`inbound=WEBHOOK` (prod). The webhook is fail-closed: if no secret is configured, or the secret
does not match, the call is rejected. `ZaloHandlers` routes updates the same way the community
SDKs do (`onCommand("start")`, `onText(regex)`, `on("message.image.received")`, `otherwise`).

## Configuration (in the application's own `application.properties`)

The `zalo.*` keys go into the **application's existing `application.properties`**; no separate
file is needed. Secrets are read from environment variables using the Quarkus syntax
`${ENV:default}`, and nested placeholders such as `${A:${B:}}` are supported.

```properties
# ---- accounts: each one is a Zalo Bot and/or an Official Account, and becomes one RA ----
zalo.accounts=tuvan
zalo.account.tuvan.ra-name=zalo-ra                    # default: zalo-ra for the 1st account, zalo-ra-<name> for the others
zalo.account.tuvan.bot.token=${ZALO_BOT_TOKEN:}
zalo.account.tuvan.bot.inbound=WEBHOOK                # NONE | POLLING (dev) | WEBHOOK
zalo.account.tuvan.bot.webhook-secret=${ZALO_WEBHOOK_SECRET:}
zalo.account.tuvan.timeout-ms=15000
zalo.account.tuvan.max-concurrent=8
zalo.account.tuvan.oa.app-id=${ZALO_OA_APP_ID:}
zalo.account.tuvan.oa.app-secret=${ZALO_OA_APP_SECRET:}
zalo.account.tuvan.oa.token-file=/var/lib/tuvan/zalo-oa-tokens.json   # required with an OA (refresh token rotates)
zalo.account.tuvan.oa.refresh-token=${ZALO_OA_REFRESH_TOKEN:}         # used only to seed a missing token file
zalo.account.tuvan.oa.zns-development=true

# ---- users: named recipients, addressed with NotifyUserCommand ----
zalo.users=chuyen-vien-thue,khach-mau
zalo.user.chuyen-vien-thue.channel=BOT               # BOT | OA | ZNS
zalo.user.chuyen-vien-thue.id=${ZALO_CHAT_CHUYEN_VIEN:}
zalo.user.chuyen-vien-thue.name=Chuyên viên thuế
zalo.user.khach-mau.channel=ZNS
zalo.user.khach-mau.id=0912 345 678                  # normalised to 84912345678
zalo.user.khach-mau.zns-template=123456
zalo.user.khach-mau.account=tuvan                    # default: first account
```

```java
// Quarkus / MicroProfile host (the ${…} placeholders are already expanded by Quarkus)
ZaloSettings zalo = ZaloSettings.from(k -> ConfigProvider.getConfig().getOptionalValue(k, String.class));
// any other host: ZaloSettings.load(Path.of("application.properties"))
for (ZaloRaEndpoint ra : zalo.endpoints()) {
    container.registerRa(ra, ra);
}
// in an SBB: the channel is taken from the configuration
zalo.sendCommand(NotifyUserCommand.text(reqId, "chuyen-vien-thue", "Hồ sơ HS-001 cần kiểm tra", reply));
```

- **Fail-fast validation.** `ZaloSettings` collects every configuration error and stops the boot
  with all of them listed at once. Errors include a bad account or user name, an invalid
  enum/number, a webhook secret outside 8–256 characters, an OA without `token-file`, a user
  pointing at a missing account, a ZNS user without a VN mobile number, and an OA/ZNS user on an
  account that has no OA.
- **Blank secrets are allowed.** The account still boots and answers `NOT_CONFIGURED`. This lets
  dev and CI run without real tokens.
- **Account scope.** A user can only be reached through its own account: sending to that user
  via a different RA is `REJECTED`.
- **Token file.** The OA token file is written atomically with mode `rw-------`.

- **Rotating OA refresh token.** Each refresh returns a new refresh token and the old one stops
  working. `OaSession` saves the new pair to `OaTokenStore` before using it. The host must
  persist that store; otherwise the OA has to be re-authorised by hand
  (`permissionUrl` → `exchangeCode`). Tokens are refreshed 5 minutes before expiry. If Zalo
  answers -216 / -124, the token is refreshed once more and the call retried.
- **ZNS development mode.** `ZaloOaConfig.znsDevelopment = true` sends with
  `mode=development`. Those messages are delivered only to the OA's admins. Turn it off once the
  templates are approved.
- **Secrets.** The bot token, app secret, access token and refresh token never appear in
  `toString()`, logs or exception messages. A test covers this.
- **Link status truth.** `isEndpointReady()` becomes true only after Zalo has accepted a real call
  (the `getMe` probe at start, or a later send).

## Sources and unverified points

- **Bot API:** method names, fields, error codes 400–433 / 503 and plan limits come from
  `bot.zaloplatforms.com/docs`.
- **OA, ZNS and OAuth v4:** URLs, the `access_token` / `secret_key` headers and the
  `{error, message, data}` envelope come from the compiled source of
  `@warriorteam/redai-zalo-sdk` 1.32.17. The official `developers.zalo.me` pages are rendered
  client-side and could not be read, so the following are **not yet checked against an
  official spec**:
  - access-token and refresh-token lifetimes;
  - which OA / ZNS error codes exist besides -216, -201, -223, -224…-227, -232, -233;
  - the exact ZNS reply fields (the code reads `data.msg_id`).
- **Before production:** check these with a real OA and a template in development mode.

## Build and test

```bash
mvn -o -f vendor-ras/ra-zalo/pom.xml install     # 32 tests; never a full reactor install
```

### Obfuscated release jar (binary distribution)

ra-zalo ships as a binary jar (owner policy). The `obfuscate` profile runs ProGuard in the
`package` phase. ra-zalo is an SDK, so `proguard.conf` keeps the public API names (hosts compile
against them) and only renames the private internals.

```bash
mvn -f vendor-ras/ra-zalo/pom.xml -Pobfuscate package   # → target/ra-zalo-<ver>-obf.jar
```

The profile is opt-in, so the plain `install` that hosts build against is unchanged. ProGuard
(`com.guardsquare:proguard-base`) and the plugin are fetched from Maven Central on the first
obfuscated build, so that build needs network access once.
