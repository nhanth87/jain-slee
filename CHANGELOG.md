# Changelog

All notable changes to **micro-jainslee** are documented here. The format
is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and
this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

**Maintainer:** Tran Nhan ([nhanth87@gmail.com](mailto:nhanth87@gmail.com)) · **License:** Dual GPLv3 + Commercial (see [`LICENSE`](LICENSE))

---

## [1.2.4-SNAPSHOT] — 2026-12-07 — SS7 dialog state: released with the dialog, replicated write-behind

Built on jSS7 9.2.14-j25 (`ss7.version`): 9.2.13 adds the `TcapDialogAdmission` hook, 9.2.14
applies `m3ua.heartbeatTime` (it was read from the JSON and ignored: 10 s whatever it said).
jSS7 `b2fa603b4` and sctp `0853f82` (same versions, later commits): a link the M3UA heartbeat
declares dead is aborted, not shut down, so it comes back seconds after the path does (ADR
0007 §5.4).

Active/active SS7 was limited to ~460 dialogs/s per GiB of heap: a dialog's state stayed
for the 300 s idle timeout after the dialog had ended. Measured on the cluster lab
(witness + 2 nodes + jSS7 MSC on one 4-core host, 1 GiB heap per node): 1000 TPS used
1.2 cores per node; now 3000 TPS completes 100% at 0.9 core per node, 5000 TPS offered
completes 93.9% with the rest refused, not timed out, and the recorded failover at
5000 TPS completes 92.3% (was 0.04%). ADR 0007 §5.

### High availability — 2027-01-01 (ADR 0007 §6)

**Upgrade: stop every member first.** A cluster that mixes this version with an older one is
refused. **A witness is now required** for two nodes: without one both stop in a split and
after a crash of either.

- **Two owners after the second merge.** A node that was cut off or frozen could keep its old
  dialog and endpoint leases as valid (an Infinispan 15.2.6 defect, worked around).
- **Partition fence silently off** when a member other than the coordinator opened a lease
  cache first.
- **SCTP endpoints are fenced.** A node without a majority closes its links; another opens them
  after a grace, and only on a lease a majority confirms.
- **A frozen node is replaced in about 4.5 s** (was 48 s) and fences itself when it resumes.
- **Watchdog** for the witness, and `ClusterWatchdog` + `microjainslee-node@.service` for nodes.

### JSR-240 roles — 2027-01-02

- **`SleeRoleCheck`** (`jainslee-core`): an SBB that does network, database or file I/O, makes
  threads, waits, or keeps shared state, and an RA that touches Profiles, SBBs or the container,
  are reported when they are registered; with `adapter-quarkus` SBBs also during the build.
  `-Djainslee.role-check=warn|strict|off` (default `warn`: applications log new warnings at
  boot, nothing else changes), `-Djainslee.role-check.allow=<classes>`.
- **`RoleArchitectureTest`** (`jainslee-tck-harness`) holds this repository to the same split.
  One breach is left in its list, `IspnMsClientSbb` (ADR 0002).
- The examples follow the split: subscriber tiers, SIP registrations, CMR sessions and counters
  moved from SBB fields, static maps and bootstrap maps into Profiles; the USSD gateways no
  longer sleep in a handler.
- **Fixed:** the three USSD gateway examples never answered `POST /api/ussd/begin`; they answer
  202, 400 or 404 through the RA now, and a dialogue runs on its own null activity.
- **Fixed:** `example/grpc-simulator` ended right after its start, and the examples called its
  service by another name (the `package` in `ussd_menu.proto`), so no menu ever arrived.

### One Quarkus build for every node — 2027-01-02

- `microjainslee.container.cluster-node-id` and `cluster-initial-hosts` are read again when the
  application starts (environment, `-D`, external configuration). Before, both were fixed in the
  build: the same build on two machines gave two nodes with one id. Without a value the node id
  is the host name of the machine it runs on, no longer that of the build or `local`.
- `MicroSleeContainer.setClusterIdentity(nodeId, initialHosts)` before `start()`, and
  `MicroSleeConfiguration.toBuilder()`.
- README: all flags in one place.

### A node that was frozen waits for its leases — 2027-01-02 (ADR 0007 §6)

- **Fixed:** a frozen node that the others had replaced opened its fence as soon as it was back
  in the view, up to 1 s before its copy of the leases was repaired. In that time it could send
  for a dialog that already had a new owner. The fence now opens only when a majority has the
  same state of the lease caches and no repair is running.
- The confirmation message changed: run the same build on every member, witness included. A node
  that gets no answer it can read stays fenced after a stall.

### Profiles shared by the cluster — 2027-01-02 (ADR 0008)

- **`sharedProfiles(true)`** (Quarkus `shared-profiles`): an SBB on any node reads and changes
  the same user data. Create, remove, `addToLong`, `updateField` and `compareAndSetField` are
  atomic across the cluster; field writes are replicated after the commit without making the
  SBB wait. Default off.
- `-Dmicrojainslee.profile.split=available|fenced`, `-Dmicrojainslee.profile.local-tables`.
- `ProfileFacility.createProfileTable(name, class)`: rows of other nodes, and rows read back
  from the durable store, are instances of the class.
- **Fixed, also without a cluster:** `addToLong`, `updateField`, `compareAndSetField`,
  `createProfile`, `removeProfile` and `removeProfileTable` did not reach the durable store
  unless a field of the row was set as well: a restart could lose a charge or bring a removed
  row back. `registerIndex` now indexes rows that exist already, and `addToLong` keeps the
  index of its field.

### Fixed

- **`ra-jss7`: a dialog's session ends when the stack releases the dialog.** A dialog the
  node closed itself (END sent through the MAP adapter — the normal end of a USSD or
  MT-SMS dialog) kept its RA session, SLEE activity, SBB entity and virtual thread, its
  lease and its owner/meta/snapshot cluster entries until the idle sweep. `Ss7TcapListener`
  now reports `onDialogReleased` (and the MAP adapter its release, under the dialog's
  app name) through the new `Ss7EventPublisher.dialogReleased`. A release notice that
  arrives after the session ended no longer opens a second session.
- **`ra-jss7`: the TCAP snapshot of an app-named dialog is removed with the dialog.** It is
  stored under the OTID; the removal used the dialog's name and left it in the cache.
- **`jainslee-core`: one dialog's SBB entity no longer handles another dialog's events.**
  With an IES dispatcher bound (`createIesDispatcher`), the per-activity entity that
  `mapEventToSbb` creates was registered as a root candidate. An event type nobody mapped
  that arrived first on a new activity (ra-jss7 reports the raw TC-BEGIN from the TCAP
  thread, the MAP dialog from another one) then got "the first SBB that accepts it" as its
  root: the entity of some other live dialog. That entity received every later event of
  the activity. Seen on the USSD gateway as one MO request handled twice (two AS calls, the
  second reply refused: 3% of the dialogs at 500 TPS on 1.2.4, 9.5% on 1.2.2), or handled
  only by the foreign entity. Such entities are no root candidates any more.
- **`jainslee-core`: `RaBootstrapPort.eventBacklog()` sees a backlog with ASYNC_COMMIT
  delivery.** It only read the router's ring, and with ASYNC_COMMIT the router hands an
  event to the SBB's thread and is done with it: the ring stayed empty however far the SBBs
  were behind, so ra-jss7 overload control refused nothing. The USSD gateway offered 2500
  TPS on a host good for about 1500 filled its heap and lost its M3UA link. The backlog now
  adds the work the SBB threads accepted and have not finished (counted in the entity
  slots, so a delivery dropped with its entity is not counted for ever). Same run after the
  fix: 67,079 dialogs refused, every client error a refusal, no link loss, 0 refused at
  1000 TPS.
- **`jainslee-core`: two threads firing the first events of one activity attach one mapped
  SBB entity.** With an IES dispatcher bound and no IES method on the SBB every lookup
  allocated a new entity id, so the single flight per id did not help: both threads attached
  an entity and each event was delivered to both. The lookup, creation and attach now run
  under a lock of the activity (`MappedSbbSingleDeliveryTest`).

### Added

- **`jainslee-cluster`: `WriteBehindLane`** — replicates per-key state from one virtual
  thread, behind the threads that change it. They only mark the key dirty; changes inside
  the window coalesce into one write; a key that ends inside the window is never written
  and never removed.
- **`ra-jss7`: dialog state is replicated write-behind** (`setReplicationDelayMs`, default
  100 ms, cluster mode). Lease, owner, meta and TCAP snapshot are written by the lane; the
  TCAP export and the serialization leave the dialog's thread. A dialog shorter than the
  window costs no cluster write. While the event queue is a quarter full, replication
  waits. `RaDialogLeaseCaches.claimLocal` / `publish` hold a lease locally first.
- **`ra-jss7`: overload control** (`setOverloadControl`, off by default). A new dialog
  that arrives while the SLEE event queue is half full or more is refused by TCAP with
  P-Abort "resource limitation" before it is created; dialogs in progress go on. Decided
  per dialog through the new jSS7 hook `TCAPProvider.setDialogAdmission`
  (`TcapDialogAdmission`, jSS7 9.2.13-j25).
- **`jainslee-api`: `RaBootstrapPort.hasReceiver(eventType)` and `eventBacklog()`** (both
  default methods). An RA can skip firing an event type no SBB's event mask accepts, and
  read how full the event queue is. `ra-jss7` uses both: of the 7.4 events of a USSD
  dialog, the 5.4 the SBB's mask dropped no longer cross the router's ring.

- **`example-ss7-cluster-lab`: M3UA heartbeat is configurable** (`M3UA_HEARTBEAT`,
  `M3UA_HEARTBEAT_MS`; off by default as in jSS7) on every link of the nodes and of the MSC.

### Changed

- **Trade-off of the write-behind window:** a node that dies loses the dialogs younger
  than the window (they were never replicated). The peer's retry opens a new dialog on a
  survivor. `setReplicationDelayMs(0)` replicates every dialog as soon as the lane gets
  to it.

---

## [Unreleased] — ra-llm, ra-zalo

### Added

- **`vendor-ras/ra-llm`** — outbound LLM chat-completion RA on the 3-port contract
  in the standard RA shape: `LlmRaEndpoint` WRAPPER (`RaEndpointPort` + `RaCommandPort`,
  lifecycle + dispatch, RA name `llm-ra` by default), `LlmResourceAdaptor` DELEGATE
  (transport, shedding, circuit breaker, delivery), `command/LlmCommand` sealed
  `OutboundCommand` (permits `ChatCompletionCommand`).
  OpenAI-compatible `/chat/completions` (OpenAI, DeepSeek, vLLM, Ollama, LM Studio,
  LiteLLM). `ChatCompletionCommand` replies on a `CompletableFuture` or fires
  `ChatCompletionEvent` on activity `reqId`. Never throws, never hangs: every command
  ends in one `ChatCompletionResult` (`OK / ERROR / TIMEOUT / UNAVAILABLE /
  NOT_CONFIGURED`); concurrency cap sheds instead of queueing; circuit breaker with a
  single half-open trial. Link status truth: `isEndpointReady()` only after a real
  successful call. JDK `HttpClient` + Jackson, no Vert.x. `jainslee-ai`'s
  `OpenAiCompatAdvisor` stays as the telemetry advisor; SBBs use this RA.
  First consumer: Legal Consultation (`lc-host`, ConsultSbb).
- **`vendor-ras/ra-zalo`** — Zalo RA on the 3-port contract (`ZaloRaEndpoint` WRAPPER,
  `ZaloResourceAdaptor` DELEGATE, sealed `ZaloCommand`) for the three Zalo business
  channels: Zalo Bot (two-way chat), Official Account v3 (follower replies) and ZNS
  (approved templates to any Zalo phone number; `VnPhone` normalises to 84xxxxxxxxx).
  Each command ends in exactly one `SendResult` (`OK / NOT_CONFIGURED / UNAVAILABLE /
  REJECTED / ERROR`) on a future or as `ZaloSendResultEvent`; the RA never retries a
  send by itself. Inbound Bot updates arrive as `ZaloUpdateEvent` from polling (dev) or
  a fail-closed webhook (prod). JDK `HttpClient` + Jackson; optional `obfuscate` profile
  (ProGuard) keeps the public API names.

---

## [Unreleased] — 2026-08-24 — ADR 0004 Runtime Wiring Hardening (P0)

### Fixed

- **Idle entity slots burned CPU** — `EntitySlot` event loop polled its queue every 50 ms, so every
  idle slot woke 20×/s (5 000 idle slots ≈ one full core). The loop now blocks on `take()` and exits
  on the existing POISON task. Test: `EntitySlotTest`.
- **Idle timer wheel ticked every ~1 ms** — `AgronaTimerWheelFacade` now parks while no timers are
  pending and `schedule()` unparks it (thread field set before `start()`). Test:
  `AgronaTimerWheelFacadeTest.idleWheelUsesNoCpu`.
- **Warn on SBBs without `@InitialEventSelect`** — such SBBs get a new entity per event that is never
  removed (per-request traffic leaks entities and slot threads). `InitialEventSelectorDispatcher` logs
  one WARN per SBB class.

### Changed

- **Profile CMP binding (BREAKING for workarounds, not source)** — the
  split-package `com.microjainslee.api.ProfileAccessorInvoker` duplicate is
  gone. `jainslee-api` ships a delegating facade over the new
  `ProfileAccessorBridge`; `jainslee-core` provides the single real
  implementation (`CoreProfileAccessorBridge`) via explicit container install +
  `META-INF/services`. Missing runtime now fails with a clear
  `IllegalStateException` instead of `UnsupportedOperationException`.
  Per-app `shadow-profile-accessor.sh` jar patches are obsolete.
- **Profile locator ownership** — `ProfileFieldStoreLocator.globalOwner()`
  added; constructing an `InMemoryProfileFacility` that replaces a different
  live global binding logs a WARN naming the previous owner (Digicom `ussdTx`
  incident class). Behavior otherwise unchanged.

### Added

- **Boot-time `@InjectRa` wiring validation** (ADR 0004 P0-3) — `start()` and
  post-start `registerSbbType()` fail fast on unresolved RA names, listing
  every `Class#field → raName` problem and the registered ports. Ordering-safe:
  deferred to injection time when no RA exists yet (S5 late-registration flow),
  where a one-time ERROR names the unresolved field. Escape hatch:
  `-Djainslee.inject-ra.validation=strict|warn|off` (default strict).
  Unresolved injections are always reported loudly at creation time (previously
  silent null ports).
- **RA state telemetry feed** (ADR 0004 P0-4) — new
  `RaObserver.onStateChange(raName, state, port)` default method; container
  publishes ACTIVE / ERROR / STOPPING / INACTIVE at every RA lifecycle point;
  `TelemetryRaObserver` mirrors into `RaCollector` so `/metrics` no longer
  shows permanent `state=UNKNOWN`.
- Tests: `ProfileAccessorInvokerFacadeTest` (api), `WiringHardeningTest`
  (core, red-check verified), telemetry state-feed test.

### Fixed

- E2E regression during development of P0-3 caught and fixed by making
  validation ordering-safe (SBB-before-RA registration flows in
  ra-grpc-server / ra-camel / ra-sip-servlet tests).

Full rationale: [docs/adr/0004-runtime-wiring-hardening.md](docs/adr/0004-runtime-wiring-hardening.md) ·
program context: [docs/improvement-proposal.md](docs/improvement-proposal.md).

---

## [Unreleased] - 2026-06-28 - Removed legacy vendor Mobicents directories (api/, container/, release/) — replaced by micro-jainslee built from scratch with JAIN SLEE 1.1 spec subset (jainslee-api, jainslee-core, jainslee-tx, jainslee-codegen, jainslee-cluster, jainslee-tck-harness, jainslee-ra-spi). Vendored reference code preserved in git history.


## [Unreleased] — 2026-07-06 — 3-Port Contract + RA Restructure + HelloWorld Templates

### Added

- **3-Port Contract (PolyVoice Pattern)** — `RaEndpointPort`, `RaCommandPort`,
  `RaBootstrapPort` interfaces for clean RA lifecycle/command/bootstrap
  separation. `@InjectRa(name)` annotation for SBB field injection.
  Wrapper+Delegate pattern for all RAs.
- **ra-http-server restructure** — New `collab/`, `command/`, `events/` sub-packages.
  `HttpServerResourceAdaptor` made generic: removed USSD routes, only
  `GET /health` + `ANY /{path}` fires `HttpWebRequestEvent`. Added
  `sendHttpResponse()` for outbound HTTP. `HttpServerCommand` to `sealed interface`.
- **HttpWebRequestEvent** — `@EventType` with `sessionId`, `method`, `path`,
  `headers`, `body`, `userAgent` for generic HTTP request handling.
- **ra-http-client restructure** — New `collab/`, `command/`, `events/` sub-packages.
  `HttpCallbackCommand` to `sealed interface` + `CallbackRequest` record.
  Retry logic (exponential backoff), `HttpClientSessionStore`,
  `HttpCallbackCompletedEvent`. Uses `java.net.http.HttpClient`.
- **example-quarkus-helloworld-web** — Quarkus template app: `bootstrap/`,
  `command/`, `events/`, `rest/`, `sbbs/` structure. `index.html` in
  `META-INF/resources/` (WAR hosting). "Hello World {userAgent}" feature.
- **example-spring-helloworld-web** — Spring Boot mirror: `@SpringBootApplication`,
  `@Configuration`+`SmartLifecycle`, `@RestController`, `static/index.html`.
  Same userAgent feature.
- **`design-ideas/jainslee-telemetry.md`** — Self-healing telemetry engine design:
  `jainslee-telemetry` module with SbbCollector, RaCollector, ErrorCollector,
  ResourceMonitor, SpunkDetector, StaleDetector, AlarmEngine, AutoReconfigEngine.
  TelemetryPort API. Separate GraalVM JS GUI layer.
- **`design-ideas/telemetry-embedded-nodejs.md`** — Dashboard with embedded Node.js
  + Next.js + shadcn/ui + Recharts + Tremor.
- **`design-ideas/telemetry-graalvm-js.md`** — Dashboard with GraalVM polyglot JS
  SSR and Preact CDN zero-build alternative.
- **`jainslee-telemetry`** — Zero-CPU passive telemetry engine with
  SbbCollector, RaCollector, ErrorCollector, ResourceMonitor,
  SpunkDetector, StaleDetector, AlarmEngine, AutoReconfigEngine,
  PrometheusExporter. AtomicLong counters, ring buffers, single daemon
  VT scheduler (30s evaluate). Micrometer + Prometheus metrics export.
  Auto-reconfig on memory/CPU/load/error/stale/RA-crash conditions
  with independent cooldown timers.
- **`jainslee-monitor`** — Steampunk-cyberpunk telemetry dashboard
  GUI. Single `index.html` + `telemetry.js`, zero build step. Served via
  Vert.x StaticHandler at `/telemetry/`. SVG arc gauges (heap/CPU),
  sparkline charts, alarm acknowledgment panel, runtime config sliders.
  2-second polling of `/api/telemetry/snapshot`. CSS-variable theme system.
- **Examples** — `example-quarkus-helloworld-web` and
  `example-spring-helloworld-web` updated with telemetry engine wiring
  and dashboard at `/telemetry/`.
- **`docs/jainslee-telemetry.md`** — 629-line comprehensive guide: architecture,
  collectors deep-dive, auto-reconfig engine, integration guide, API reference,
  Prometheus/Grafana setup, configuration reference.
- **`docs/telemetry-gui.md`** — 356-line dashboard guide: screenshot description,
  layout breakdown, real-time update mechanism, SVG gauge implementation,
  alarm acknowledgment flow, config panel, CSS variable theming.
- **`docs/microjainslee-design.md`** — 319-line architecture document: goals,
  module map, event router pipeline, VT pool deep-dive, 3-port RA contract,
  adapter pattern, telemetry & self-healing section, concurrency contract,
  failure modes, design decision log.

### Changed

- **ra-http-server** — `HttpServerSessionStore`, `HttpServerSessionPreparer`
  to `collab/`. `HttpServerCommand` to `command/`. `HttpBeginEventFactory`
  to `events/`. Imports updated across all examples.
- **ra-http-client** — `HttpCallbackCommand` to `command/`. New
  `collab/HttpClientSessionStore`, `events/HttpCallbackCompletedEvent`.
- **USSD examples** (`example-quarkus-ussdgw`, `example-spring-ussdgw`,
  `example-embedded-j25-ussdgw`) updated for generic RA: USSD events now app-level.
- **example/hello-world-web/** removed, replaced by structured templates.

### Deprecated

- USSD-specific endpoints in `ra-http-server`. Apps must handle USSD via
  `HttpWebRequestEvent` or REST controllers.

## [Unreleased]

### Changed

- **Documentation refresh** — `README.md`, `docs/microjainslee-design.md`, and
  `docs/run-testcase-100k-sbb.md` updated with Mermaid architecture/sequence
  diagrams, function-call tables aligned to actual source
  (`MicroJainsleeProcessor`, `MicroSleeContainer.attach`,
  `SleeTimerSchedulerBridge`), and a clarified dual-license section.
  `docs/TCK_TIMER_CUTOVER.md` is kept as background reading for anyone
  migrating from the JBoss/Mobicents stack.

## [1.1.0] — 2026-06-26

First public release after the Phase 3 + Phase 3.5 work landed. R&D-only;
not for production packaging.

### Added

- **VirtualThreadSbbEntityPool** — one parked Java 25 virtual thread per
  SBB ID with a `LinkedBlockingQueue<Runnable>` for event delivery.
  Guarantees JAIN SLEE §8.4 single-threaded per-SBB ordering without
  locks. Reflection-based executor shim keeps `jainslee-core` Java 8
  source/target compatible.
- **`jainslee-spring-boot-starter`** — Spring Boot 3.3.0 auto-configuration:
  `MicroSleeContainer`, `MicroSleeConfiguration`, `EventRouter`,
  `TimerPort`, `InMemoryActivityContextNamingFacility` exposed as
  beans. `SmartLifecycle` mapping for `start()`/`stop()`. `application.yml`
  property binding under `microjainslee.*`. Uses `jakarta.*` namespace.
- **`adapter-quarkus`** (parent + runtime + deployment) — Quarkus 3.15.1
  extension. `MicroJainsleeProcessor` `@BuildStep` chain produces
  synthetic CDI beans; `MicroJainsleeRecorder` `@Recorder` stashes the
  container across the build-time / runtime boundary. Jandex scan for
  `@Sbb`-annotated classes; `ShutdownContextBuildItem` shutdown hook.
- **`adapter-jakartaee`** — Jakarta EE 9 `@Singleton @Startup @LocalBean`
  EJB. `@PostConstruct` builds the container from `microjainslee.config.*`
  system properties and binds `MicroSleeContainer`, `EventRouter`,
  `TimerPort`, `ActivityContextNamingFacility` into JNDI at
  `java:global/microjainslee/*`. Uses `jakarta.ejb.*` /
  `jakarta.annotation.*` / `javax.naming.*`.
- **`jainslee-apt`** — Javac annotation processor. Scans
  `@SbbAnnotation` / `@DeployableUnit` / `@EventType` and emits
  `META-INF/microjainslee/sbb-index.properties` at compile time.
  Uses `AnnotationMirror` API to read `Class[]` members safely. SPI
  registered via `META-INF/services/javax.annotation.processing.Processor`.
- **`SbbEntityPoolStressTest`** — 246 LOC covering create + pending +
  cancel lifecycle at 10K / 50K / 100K SBB scales. Verifies
  `lastSeq+1 == seq` for every task to enforce single-threaded ordering.
  Measured on Java 25.0.3 / 4 cores / 8 GB heap: 100K scenario finishes
  in 5.7 s with `liveThreads=14`.
- **`VirtualThreadSbbEntityPoolTest`** — 12 unit tests covering
  acquire/release/shutdown/prewarm/concurrent-entity-creation races.
- **`MicroJainsleeAutoConfigurationTest`** — Spring Boot context-loads
  the auto-configuration and asserts all 6 beans are present and the
  container is `STARTED`.
- **`docs/microjainslee-design.md`** — 615-line architecture document
  (goals/non-goals, module map, event router pipeline, virtual-thread
  pool deep-dive, timer bridge, annotation processor, runtime
  integrations, configuration model, concurrency contract, failure
  modes, design-decision log).
- **`docs/run-testcase-100k-sbb.md`** — 374-line step-by-step
  stress-test guide (prerequisites, mvn commands per scenario,
  output interpretation, hardware tuning, adding a new scale point,
  troubleshooting).
- **Dual license**: `LICENSE` rewritten as Section A (full GPLv3
  verbatim) + Section B (Commercial License summary). New
  `COMMERCIAL_LICENSE.md` with 8 sections, pricing tiers
  (Indie $1.2K/yr / Small biz $6K/yr / Enterprise $25K+/yr / OEM custom),
  and procurement instructions. Copyright (c) 2026 Tran Nhan.
- **Maintainer info in `pom.xml`**: `<licenses>`, `<developers>` (Tran
  Nhan / nhanth87 / nhanth87@gmail.com), `<scm>`, `<organization>`
  blocks.
- **License headers on every `.java` source file** (52 files) —
  9-line stamp with project name, dual-license line, copyright,
  maintainer email.

### Changed

- **`MicroSleeContainer.registerSbb`** now wires the per-SBB virtual
  thread pool, so events for a given SBB ID execute on the SBB's
  owning VT. The in-line `new SimpleSbbLocalObject(...)` instantiation
  is preserved as a thin path for tests that don't need the pool.
- **`EventRouter`** reworked to look up the SBB entity via the pool
  and dispatch through `entity.submit(...)` rather than running on the
  Disruptor's consumer thread.
- **`MicroSleeConfiguration`** gains `sbbPoolMin` / `sbbPoolMax` /
  `sbbPerVirtualThread` builder fields with validation
  (`min >= 0`, `max >= 1`, `min <= max`).
- **`SbbEntityPool`** refactored as a backward-compat facade over
  `VirtualThreadSbbEntityPool`. New constructor signature
  `SbbEntityPool(int min, int max, boolean perVirtualThread)`;
  the old `SbbEntityPool(int poolSize)` is preserved.
- **`README.md`** rewritten (935 lines) — covers What/Quickstart/
  Modules/Architecture/Code flow/Quarkus/RA/SBB lifecycle/Profile/ACNF/
  Timer/Stress test/Build/Comparison vs JBoss/Operational/Docs/
  License sections. New badges for Java 25, Virtual Threads, dual
  license, and maintainer.
- **All new code uses `org.apache.logging.log4j.Logger`** via
  `LogManager.getLogger` — never `System.out`/`System.err`.

### Security

- Dual-licensed under GPLv3 (open-source) OR a separate Commercial
  License (proprietary use). See [`COMMERCIAL_LICENSE.md`](COMMERCIAL_LICENSE.md).
- Original RestComm JAIN-SLEE v8 inheritance (AGPL-3.0) is **removed**
  from micro-jainslee; the legacy `container/`, `api/`, `tools/`
  directories retain the original AGPL-3.0 license (untouched).

### Known limitations

- No TCK run — explicitly out of scope for R&D.
- No cluster / HA — single-JVM only.
- No JSR-77 management MBeans — embedding runtime is responsible.
- The `SleeTimerSchedulerBridge` reuses jSS7's `TimerType.TCAP_INVOKE_TIMEOUT`
  as a placeholder until jSS7 exposes a dedicated SLEE timer type.
- `adapter-jakartaee` and `jainslee-apt` lack in-process unit tests
  (the former requires WildFly; the latter was verified via a manual
  fixture compilation).

---

## [1.0.0] — 2024 (RestComm inheritance)

- Initial scaffold of `jainslee-api`, `jainslee-core`, `ra-connectors`.
- LMAX Disruptor event router. jSS7 Scheduler 9.4.0 wired through
  `SleeTimerSchedulerBridge`. log4j2 logging.

[1.1.0]: https://github.com/nhanth87/jain-slee/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/nhanth87/jain-slee/releases/tag/v1.0.0
