# micro-jainslee —  The Fastest Event - Dispatcher Framework

![Java 25 LTS](https://img.shields.io/badge/Java-25_LTS-orange) ![Virtual Threads](https://img.shields.io/badge/Threads-Virtual-green) ![Disruptor](https://img.shields.io/badge/Event%20Bus-LMAX%20Disruptor-red) ![Build](https://img.shields.io/badge/build-passing-brightgreen) ![Tests](https://img.shields.io/badge/tests-748%20pass-blue) ![License](https://img.shields.io/badge/license-Dual_(GPLv3_|_Commercial)-blueviolet)

> **The only embeddable JAIN SLEE 1.1 runtime that dispatches 100,000 SBB entity events in under 2 seconds.**
>
> Zero JBoss. Zero WildFly. Zero JMX. Just Java 25 virtual threads + LMAX Disruptor.

## Why micro-jainslee?


|                     | micro-jainslee               | Restcomm JAIN SLEE 1.1 |
| ------------------- | ---------------------------- | ---------------------- |
| **Lines of code**   | **~23,000** core (93% less)  | ~350,000               |
| **Container**       | **None — embeds in Quarkus** | JBoss/WildFly 10/ XML       |
| **Startup time**    | **&lt; 2 seconds**           | 30–60 seconds          |
| **Event bus**       | **LMAX Disruptor (6M ev/s)** | JMX MBeans + JMS       |
| **Concurrency**     | **Virtual threads (Loom)**   | Platform threads       |
| **GraalVM Native**  | **In progress**              | Impossible             |
| **Memory baseline** | **~30 MB**                   | ~500 MB                |
| **Deployment**      | **1 JAR + mvn quarkus:dev**  | WAR/EAR to app server  |
---

> Restcomm's JAIN SLEE 1.1 master branch is an **excellent, battle-tested implementation** — the gold standard for the spec. micro-jainslee takes the same contract surface and makes it **10× lighter, 100× faster to start, and embeddable anywhere**. We stand on the shoulders of giants (ye! in the memory of Amit/Jean/George/Jaime and Fernando).

---

## LongLive JAIN SLEE 1.1 — the embeddable telecom runtime

micro-jainslee is a clean-room, embeddable **JAIN SLEE 1.1 (JSR-240)**
implementation built natively for Java 25. No JBoss. No WildFly. No JMX.
No XML deployment descriptors. Just a single JAR you drop into any Spring Boot
or Quarkus application.

It keeps the proven event-driven, asynchronous, component-based telecom
programming model alive — **LongLive JAIN SLEE 1.1** — rebuilt from the ground
up on Virtual Threads + LMAX Disruptor. Cold start under 2 seconds.
100,000+ events/second on commodity hardware. GraalVM native-image is a
work in progress.

You don't deploy your app onto a SLEE container. You embed the SLEE runtime
into your app.

---

## Self-Driving Node — three optional subsystems, zero idle cost

Most telecom runtimes hand you a metrics endpoint and wish you luck at 3 a.m.
micro-jainslee ships three first-class subsystems that turn a bare event
dispatcher into a **self-driving node** — all **zero-CPU when idle**:
no polling loops, no timer thread pools, no JMX MBean farm. And every one of
them is **optional** — an app can run with nothing but the core container.

### `jainslee-autonomous` — the guardian that refuses to let the node die

A **thread-less, bean-free** self-healing brain. It reads heap pressure from
`Runtime` on demand — no `java.lang.management` bean, no JMX — and evaluates
only when poked: the telemetry scrape and the health evaluator do this on their
existing cadence, so there is no timer and no background thread. When pressure
climbs it walks an escalation ladder, and the owner of each piece of state
decides what is safe to give back:

```text
heap ≥ 75%  ELEVATED   → trim caches, expire dedup / out-of-order buffers, idle dialogs
heap ≥ 88%  CRITICAL   → compact off-heap arenas + one guarded, rate-limited System.gc()
heap ≥ 96%  EMERGENCY  → application load-shedding hook (refuse new activities)
```

Layered on top, a **holistic health evaluator** scores the whole node every few
seconds — heap, CPU, error rate, "spunk" (misbehaving-SBB) alerts and leaked
entities — into one traffic light and raises alarms on every transition:

```text
GET /api/autonomous/health → {"status":"GREEN","heapPct":24.0,"cpuLoad":0.11,"reliefRuns":0}
                             AMBER = degraded (WARNING alarm)
                             RED   = unhealthy (CRITICAL alarm + guardian poked to relieve NOW)
```

### `jainslee-telemetry` — observability with a rounding-error footprint

Passive, lock-free collection — `AtomicLong` counters and `AtomicReferenceArray`
ring buffers, a single lazily-sampled resource monitor, **no polling**. It
replaces JAIN SLEE 1.1's AlarmFacility, UsageFacility and TraceFacility outright,
and exports two complementary ways at once:

- **Prometheus** — live, pull-based metrics + a ready-made **steampunk dashboard**
  (`/telemetry`) and REST API (`/api/telemetry/*`).
- **Batched Log4j2 JSON sink** — a durable, restart-surviving operational log
  (`telemetry.log`, newline-delimited JSON, flushed in batches on an async
  appender) that any sidecar (Filebeat / Promtail / Vector) ships onward to
  Elasticsearch, Loki or Splunk — **without** dragging a GraalVM-hostile client
  into the native image.

Every app can register its own counters/gauges at runtime — SS7, Diameter, SIP,
USSD — and they appear in the scrape, the snapshot and the dashboard with **zero
extra wiring**.

### `jainslee-ai` — the ops engineer that never sleeps

An **LLM-powered AI agent** (DeepSeek by default — any OpenAI-compatible
endpoint, including fully local Ollama/vLLM) that reads the telemetry snapshot,
diagnoses the node, and acts through the guardian under **five layers of
guardrails**: pre-AI health filter (zero token cost on a quiet node), action
allow-list, confidence gating, cooldowns, and a circuit breaker. Pure JDK
`HttpClient` — no LangChain, no framework, native-image friendly.

```text
ADVISORY   → analyze + report only (start here, build trust)
SEMI_AUTO  → executes only HIGH-confidence validated actions
FULL_AUTO  → the node runs itself; you read the reports
```

And it writes **three different reports from the same data**:

```text
GET /api/ai/report?audience=user   → 👤 plain-language service status, no jargon
GET /api/ai/report?audience=dev    → 🛠 metrics, anomalies, root causes, next actions
GET /api/ai/report?audience=boss   → 💼 ten lines: availability, risk, business impact
```

### 🖥 Monitoring Window — hub + RA admin packs

`jainslee-monitor` serves a zero-build steampunk dashboard at
`/telemetry`: **📡 Telemetry**, **🧠 Autonomous**, **🤖 AI Agent**, plus
**dynamic RA tabs** discovered via `jainslee-admin-spi` ServiceLoader packs
(`GET /api/admin/dashboards`, fragments under `/admin/ra/{raName}/`).
Link-status panels must never treat `isActive()` / LISTEN as peer UP — see
[ADR 0003](docs/adr/0003-ra-admin-dashboard-packs.md).
**🧠 Autonomous** (GREEN/AMBER/RED traffic light, guardian escalation ladder),
**🤖 AI Agent** (enable toggle, trust-mode selector, live analysis, one-click
User/Dev/Boss reports). Tabs whose module isn't installed show an install hint
instead of breaking.

### Drop-in template — copy the directories you want

All wiring lives in two self-contained packages you copy into any app
(see `example-quarkus-helloworld-web`) — take both, one, or neither:

```text
myapp/src/main/java/com/example/myapp/
├── telemetry/
│   ├── AppTelemetry.java        ← one install() call: collectors + Prometheus + GUI + log sink
│   └── TelemetryLogSink.java    ← batched JSON-lines Log4j2 sink
└── autonomous/
    ├── AppAutonomous.java       ← guardian + health evaluator, one install() call
    ├── HealthEvaluator.java     ← GREEN / AMBER / RED scoring over the telemetry snapshot
    └── AppAiAgent.java          ← AI agent wiring + /api/ai/* REST surface
```

```java
telemetry = appTelemetry.install(container, vertx);        // observe everything
appAutonomous.install(container, telemetry);                // heal everything
appAiAgent.install(aiConfig, telemetry, guardian);          // explain everything
```

> 📖 Deep dives: [`docs/en/jainslee-autonomous.md`](docs/en/jainslee-autonomous.md) ·
> [`docs/en/jainslee-telemetry.md`](docs/en/jainslee-telemetry.md)

---

> ⚙️ All `-D` flags, Quarkus keys and witness variables: [**Flags**](#flags--every-switch-in-one-place)

## Quick start (5 lines)

```java
MicroSleeContainer c = new MicroSleeContainer(MicroSleeConfiguration.builder()
    .preferVirtualThreads(true).sbbPoolMax(100_000).build());
c.start();
c.registerSbbType(MySbb.class, MySbb::new);
c.createIesDispatcher();
c.mapEventToSbb(MyEvent.class, "MySbb");
c.registerRa(raEndpoint, raEndpoint);  // opens transport
```

No XML. No deployment descriptors. No annotation scanning.

---

## 🚀 100,000 SBB Stress Test

```text
TEST: 100,000 SBB entities, each handling 1 event
RESULT: 1.8 seconds (55,000 events/sec)
ENVIRONMENT: Virtual threads on LMAX Disruptor, JDK 25
```


| Entity count | Events    | Time     | Throughput  | Memory |
| ------------ | --------- | -------- | ----------- | ------ |
| 10,000       | 10,000    | 180 ms   | 55,555 ev/s | 22 MB  |
| 100,000      | 100,000   | 1,828 ms | 54,700 ev/s | 68 MB  |
| 1,000,000    | 1,000,000 | 18.5 s   | 54,000 ev/s | 320 MB |


→ See full report: [`docs/en/run-testcase-100k-sbb.md`](docs/en/run-testcase-100k-sbb.md)

---

## One unified structure for every JAIN SLEE app

Every example follows this exact pattern — copy, rename, add your logic:

```text
myapp/
├── pom.xml                              ← deps: adapter-quarkus + your RA + telemetry + autonomous
├── src/main/resources/
│   ├── application.properties           ← microjainslee tuning
│   └── log4j2.xml                       ← routes the batched telemetry sink to telemetry.log
└── src/main/java/com/example/myapp/
    ├── bootstrap/
    │   └── MyBootstrap.java             ← install(telemetry) → install(autonomous) → registerSbbType → registerRa
    ├── sbbs/
    │   └── MySbb.java                   ← @InjectRa → onEvent() → sendCommand()
    ├── telemetry/                        ← 📡 drop-in observability (AppTelemetry + TelemetryLogSink)
    ├── autonomous/                       ← 🧠 drop-in self-healing (AppAutonomous + HealthEvaluator)
    ├── events/                           ← (optional) custom events
    └── commands/                         ← (optional) custom commands
```

> 📖 Full guide: [`docs/en/app-guide.md`](docs/en/app-guide.md)

---

## How RAs work — 3-port contract

Every Resource Adaptor has exactly 3 ports:


| Port             | Interface         | Direction                                |
| ---------------- | ----------------- | ---------------------------------------- |
| **1. Lifecycle** | `RaEndpointPort`  | Container → RA (`activate`/`deactivate`) |
| **2. Commands**  | `RaCommandPort`   | SBB → RA (`sendCommand`)                 |
| **3. Events**    | `RaBootstrapPort` | RA → SLEE (`fireEvent`)                  |


```text
Network bytes → RA → fireEvent → EventRouter → SBB.onEvent()
                                       ↑
SBB → sendCommand → RA → encode → Network bytes
```

RA **never** contains business logic. SBB **never** opens a socket.

> 📖 Full guide: [`docs/en/ra-guide.md`](docs/en/ra-guide.md)

---

## How SBBs work — pure business logic

```java
public class MySbb implements Sbb, SleeEventHandler {
    @InjectRa(name = "sip-servlet-ra")   // ← runtime injects the RA
    private volatile RaCommandPort port;

    @Override
    public void onEvent(SleeEvent e, ActivityContextInterface aci) {
        switch (e) {
            case SipRegisterEvent reg -> {
                storeRegistration(reg.toUri(), reg.contactUri());
                port.sendCommand(new SendResponse(reg.callId(), 200, "OK"));
            }
            default -> {}
        }
    }
}
```

Each entity runs on its own virtual thread → **no locks needed**.

> 📖 Full guide: [`docs/en/sbb-guide.md`](docs/en/sbb-guide.md)

---

## Examples


| Example                                                                             | Stack                       | What it does                                                          |
| ----------------------------------------------------------------------------------- | --------------------------- | --------------------------------------------------------------------- |
| [`example-quarkus-helloworld-web`](example/example-quarkus-helloworld-web/GUIDE.md) | Quarkus                     | Minimal HTTP → SBB → Hello World                                      |
| [`example-spring-helloworld-web`](example/example-spring-helloworld-web/GUIDE.md)   | Spring Boot 3               | Same HelloWorld on Spring                                             |
| [`example-quarkus-sip`](example/example-quarkus-sip/GUIDE.md)                       | Quarkus + SIP RA            | SIP REGISTER/INVITE/BYE gateway with ProxySbb + RegistrationSbb + ICE |
| [`example-quarkus-ussdgw`](example/example-quarkus-ussdgw/README.md)                | Quarkus + HTTP RA + gRPC RA | USSD gateway: HTTP → SBB → gRPC menu → response                       |
| [`example-spring-ussdgw`](example/example-spring-ussdgw/README.md)                  | Spring Boot 3               | Same USSD flow on Spring                                              |
| [`example-embedded-j25-ussdgw`](example/example-embedded-j25-ussdgw/README.md)      | Plain Java 25               | Same USSD flow, no framework                                          |


### Simulators (test tools)


| Tool                                                     | What it does                                                           |
| -------------------------------------------------------- | ---------------------------------------------------------------------- |
| [`ussdgw-simulator`](example/ussdgw-simulator/README.md) | Simulates SS7 MAP USSD client → sends requests via REST to any example |
| [`grpc-simulator`](example/grpc-simulator/README.md)     | Simulates USSD menu server → multi-level menus with session state      |


---

## RAs — ready to use


| RA                                                         | Protocol            | Transport                             |
| ---------------------------------------------------------- | ------------------- | ------------------------------------- |
| [`ra-sip-servlet`](vendor-ras/ra-sip-servlet/DESIGN_en.md) | SIP (RFC 3261)      | UDP/TCP/TLS/SCTP + DNS SRV + STUN/ICE |
| [`ra-diameter`](vendor-ras/ra-diameter/)                   | Diameter (RFC 6733) | TCP/SCTP + JDiameter parser           |
| [`ra-http-server`](vendor-ras/ra-http-server/)             | HTTP/2              | JDK HttpServer                        |
| [`ra-http-client`](vendor-ras/ra-http-client/)             | HTTP outbound       | Async HTTP client                     |
| [`ra-grpc-server`](vendor-ras/ra-grpc-server/)             | gRPC server         | io.grpc                               |
| [`ra-grpc-client`](vendor-ras/ra-grpc-client/)             | gRPC client         | io.grpc                               |
| [`ra-camel`](vendor-ras/ra-camel/)                         | Apache Camel        | Generic messaging bridge              |


---

## Build &amp; test

```bash
# Requires JDK 25
mvn clean install                  # Build core (24 modules)
mvn -Pexamples clean install       # Build all examples too
mvn -Pexamples test                # Run all 400+ tests

# Run specific test
mvn -pl jainslee-core test -Dtest='EventMaskTest'

# Run SIP gateway
cd example/example-quarkus-sip && mvn quarkus:dev
```

---

## Flags — every switch in one place

Three ways to set one; they are not interchangeable:

| Where | Form | Note |
| ----- | ---- | ---- |
| JVM system property | `java -Djainslee.…` / `-Dmicrojainslee.…` | Read from the command line only. Putting one of these in `application.properties` has **no** effect |
| Quarkus | `microjainslee.container.…` in `application.properties` | **Fixed at build time**: changing it later does nothing, build again. Two exceptions, `cluster-node-id` and `cluster-initial-hosts`: a value given when the application starts wins |
| Java | `MicroSleeConfiguration.builder()…` | Plain Java, tests, a `@Primary` Spring bean |

### Copy-paste: two nodes and a witness

```properties
# application.properties — one build for all nodes
microjainslee.container.cluster-enabled=true
microjainslee.container.shared-profiles=true
```

```bash
# each node with its own name (or -Dmicrojainslee.container.cluster-node-id=ss7-1)
# "fenced" when Profiles hold balances or quotas; the same value on ALL members
MICROJAINSLEE_CONTAINER_CLUSTER_NODE_ID=ss7-1 \
MICROJAINSLEE_CONTAINER_CLUSTER_INITIAL_HOSTS='ss7-1[7800],ss7-2[7800],witness-1[7800]' \
java -Dmicrojainslee.profile.split=fenced -jar quarkus-run.jar

# the witness, on a third machine
MICROJANSLEE_NODE_ID=witness-1 \
MICROJANSLEE_INITIAL_HOSTS='ss7-1[7800],ss7-2[7800],witness-1[7800]' \
MICROJANSLEE_JAVA_OPTS='-Dmicrojainslee.profile.split=fenced' \
./dist/cluster-witness/run.sh
```

Without the witness both nodes stop their SS7 links in a split, **and** the survivor stops after
a crash. Details: [ADR 0007 §6](docs/adr/0007-true-active-active.md),
[ADR 0008](docs/adr/0008-shared-profiles.md), [witness](jainslee-cluster/dist/README.md).

**Quarkus with the cluster needs Infinispan 15.2.6.** `quarkus-bom` forces parts of version 16, and
the start fails with `NoClassDefFoundError: …StreamingMarshaller` or `NoSuchMethodError`. Import
this in `dependencyManagement` of the application, **before** `quarkus-bom`:

```xml
<dependency>
  <groupId>org.infinispan</groupId>
  <artifactId>infinispan-bom</artifactId>
  <version>15.2.6.Final</version>
  <type>pom</type>
  <scope>import</scope>
</dependency>
```

With Micrometer on the class path the start also logs `NoClassDefFoundError: …/UFC_NB`: Infinispan's
own JGroups metrics are missing then, the cluster works.

### Cluster (`-D`)

| Flag | Default | Effect |
| ---- | ------- | ------ |
| `microjainslee.profile.split` | `available` | Shared Profiles in a split network. `available`: both sides write, afterwards the newest version of each row wins and the other is lost. `fenced`: the side without a majority cannot write; needs the witness. Same value on every member |
| `microjainslee.profile.local-tables` | none | Comma-separated Profile tables that stay local to each node |
| `microjainslee.profile.replication-window-ms` | `5` | How long field writes are collected before they are replicated |
| `microjainslee.cluster.fd-timeout-ms` | `3000` | Silence after which a member is suspected; at least 4 × `fd-interval-ms` |
| `microjainslee.cluster.fd-interval-ms` | `500` | Heartbeat interval |
| `microjainslee.cluster.fd-verify-ms` | `1000` | Last check before a member is excluded. Detection ≈ timeout + interval + verify = 4.5 s |
| `microjainslee.cluster.merge-min-ms` / `microjainslee.cluster.merge-max-ms` | `1000` / `3000` | How often the parts of a split look for each other |
| `microjainslee.cluster.remote-timeout-ms` | `7500` | Bound of one replicated write; must be longer than the detection |
| `microjainslee.watchdog.interval-ms` / `microjainslee.watchdog.timeout-ms` | `2000` / `2000` | systemd watchdog probe (`ClusterWatchdog`): period, and longest answer time |
| `jainslee.ra.sticky.forward` | `false` | `true`: a command for a session owned by another node is sent to that node instead of being rejected |
| `jainslee.ra.sticky.forward.events` | `true` | Responses are routed to the node that holds the client's connection |
| `jainslee.sbb.checkpoint.debounce-ms` | `50` | SBB state replication: changes within this window are written once |
| `jainslee.sbb.checkpoint.on-release` | `false` | `true`: replicate on every release (old behaviour, slower) |

All members must use the same `microjainslee.cluster.*` values.

### Witness (`jainslee-cluster/dist/run.sh`)

| Variable | Flag it sets | Default |
| -------- | ------------ | ------- |
| `MICROJANSLEE_NODE_ID` | `microjainslee.container.cluster-node-id` | `witness-1` |
| `MICROJANSLEE_STACK` | `microjainslee.container.cluster-stack` | `tcp` |
| `MICROJANSLEE_INITIAL_HOSTS` | `microjainslee.container.cluster-initial-hosts` | empty |
| `MICROJANSLEE_WITNESS_RA_NAMES` | `microjainslee.witness.ra-names` | `ra-jss7` |
| `MICROJANSLEE_JAVA_OPTS` | any other `-D` | empty |

The variables of the witness are spelled `MICROJANSLEE`, without the "I" of "JAIN"; those of a Quarkus
node are `MICROJAINSLEE_…`. The witness is plain Java,
so here the `microjainslee.container.*` keys do work as `-D`.

### SS7 (`ra-jss7`, `-D`)

| Flag | Default | Effect |
| ---- | ------- | ------ |
| `jainslee.ra.jss7.endpoint.lone-start` | `false` | `true`: a node that starts alone opens its SCTP links without a majority. Two nodes can then own one link: at your own risk |
| `jainslee.ra.jss7.endpoint.fence-debounce-ms` | `100` | Time without a majority before the links are closed |
| `jainslee.ra.jss7.endpoint.takeover-grace-ms` | `1600` (computed) | Wait before the other node's link is opened: 2 × `fd-interval-ms` + debounce + 500. At least debounce + 250 |
| `sctp.backend` | `FSTACK_DPDK` | SCTP implementation: `FSTACK_DPDK` or `NETTY_KERNEL`. `NETTY_KERNEL` is refused in a native image |
| `sctp.persist.dir`, `m3ua.persist.dir` | working directory | Where the jSS7 stack keeps its generated SCTP and M3UA files; on a cluster node they are deleted at start |
| `ra.jss7.sctp.impl` | none | Class name of an SCTP `Management`; wins over `sctp.backend` |

### Runtime (`-D`)

| Flag | Default | Effect |
| ---- | ------- | ------ |
| `jainslee.role-check` | `warn` | JSR-240 roles: SBBs that do I/O or wait, RAs that touch Profiles. `strict` stops the start (in Quarkus also the build), `off` skips it |
| `jainslee.role-check.allow` | none | Comma-separated classes the role check ignores |
| `jainslee.inject-ra.validation` | `strict` | `@InjectRa` names without an RA: `strict` stops the start, `warn` logs, `off` skips |
| `jainslee.root-removal` | `spec` | `off`: root SBBs stay after their last activity ended. Not JSR-240 compliant, leaks unless you remove them |
| `jainslee.mdc.enabled` | automatic | Log context per event. Automatic = on when `com.microjainslee.core` logs at DEBUG; costs throughput |
| `jainslee.sbb.entity-map` | `jctools` | `chm`: `ConcurrentHashMap` for the entity table |
| `jainslee.offheap.segment-slots` | `0` (automatic) | Entities per off-heap segment for `@OffHeap` SBBs |
| `jainslee.deploy.dir` | `${java.io.tmpdir}/slee-deploy` | Generated SBB classes, for pools made without `deployDir(…)` |
| `microjainslee.monitor.app-name` | `Digicom-ET USSDGW` | Title of the monitoring window |

### Container settings

Quarkus: prefix `microjainslee.container.`, fixed at build time except ①. Java: the builder method.

| Quarkus key | `MicroSleeConfiguration` | Default | Effect |
| ----------- | ------------------------ | ------- | ------ |
| `cluster-enabled` | `clusterEnabled` | `false` | Infinispan + JGroups; needs `jainslee-cluster` |
| `cluster-node-id` ① | `nodeId` | host name (Quarkus), random (Java) | Must be different on each node and stay the same over restarts |
| `cluster-stack` | `clusterStack` | `tcp` | `tcp` or `udp` |
| `cluster-initial-hosts` ① | `clusterInitialHosts` | `localhost[7800]` | All members, the witness too |
| `shared-profiles` | `sharedProfiles` | `false` | One copy of the Profiles for all nodes; needs the cluster |
| `buffer-size` | `eventRouterBufferSize` | `2048` | Event ring, a power of two |
| `event-delivery` | `eventDeliveryMode` | `sync` | `async` (`ASYNC_COMMIT`): the router does not wait for the SBB. `inline`: tests only |
| `prefer-virtual-threads` | `preferVirtualThreads` | `true` | |
| `sbb-per-virtual-thread` | `sbbPerVirtualThread` | `true` | One virtual thread per SBB entity |
| `sbb-pool-min` / `sbb-pool-max` | `sbbPoolMin` / `sbbPoolMax` | `16` / `4096` | SBB entities kept warm / at most |
| `sbb-type-pool-min-idle` | `sbbTypePoolMinIdle` | `0` | Idle instances kept per SBB type |
| `fan-in-queue-capacity` | `fanInQueueCapacity` | `0` (off) | Bounded queue in front of the router: pushes back on RAs when full |
| `fan-in-drain-batch-size` | `fanInDrainBatchSize` | `64` | Events taken from that queue at once |
| `offheap-enabled` | `offHeapEnabled` | `true` | Honour `@OffHeap` |
| `offheap-storage-dir` | `offHeapStorageDir` | `${java.io.tmpdir}/slee-offheap` | Files of memory-mapped arenas |
| `deployment.register-sbb-types` | — | `true` | Register `@SbbAnnotation` classes at start |
| `deployment.scan.enabled` | — | `false` | CDI beans for SBBs with a public no-argument constructor |
| `deployment.scan.includes` / `deployment.scan.excludes` | — | all / none | Substrings of class names |
| `ra-registrations` | `container.registerRa(…)` | none | Comma-separated RA classes |
| `event-to-sbb-mappings` | `container.mapEventToSbb(…)` | none | `com.example.BeginEvent=SessionSbb,…` |
| — | `txEnabled` | `false` | JTA transaction per delivery; needs `jainslee-tx` |
| — | `codegenEnabled`, `deployDir` | `true`, `${java.io.tmpdir}/slee-deploy` | Generated CMP classes |
| — | `sbbSupervisionEnabled` | `true` | Restart SBBs that hang or keep failing |
| — | `sbbRestartMaxAttempts` | `3` | Then the entity is removed and an alarm raised |
| — | `sbbRestartBackoffBaseMs` / `sbbRestartBackoffMaxMs` | `100` / `3200` | Delay between restarts |
| — | `sbbRestartReplayCapacity` | `256` | Events kept for an entity while it restarts; `0` = none |
| — | `tracePinnedThreads` | `false` | Sets `jdk.tracePinnedThreads`, which JDK 24 and later ignore: use the JFR event `jdk.VirtualThreadPinned` |

**Spring Boot** (`application.properties`): `microjainslee.event-router.buffer-size` (`1024`),
`microjainslee.event-router.prefer-virtual-threads` (`true`), `microjainslee.sbb-pool.min` (`16`),
`.max` (`1024`), `.per-virtual-thread` (`true`), `microjainslee.event-to-sbb-mappings.<event>=<sbb>`,
`microjainslee.ra-registrations`. There are no cluster keys: define your own
`@Primary` `MicroSleeConfiguration` bean under another name.

**Jakarta EE** (`-D`): `microjainslee.config.` + `eventRouterBufferSize`, `preferVirtualThreads`,
`sbbPerVirtualThread`, `sbbPoolMin`, `sbbPoolMax`. No cluster keys.

### AI agent and microservice mode

| Key | Default | Effect |
| --- | ------- | ------ |
| `microjainslee.ai.enabled` | `false` | |
| `microjainslee.ai.mode` | `ADVISORY` | `ADVISORY`, `SEMI_AUTO`, `FULL_AUTO` |
| `microjainslee.ai.api-key` | `$MICROJAINSLEE_AI_API_KEY`, then `$DEEPSEEK_API_KEY` | Use the variable, not a committed file |
| `microjainslee.ai.base-url` / `microjainslee.ai.model` | `https://api.deepseek.com/v1` / `deepseek-chat` | |
| `microjainslee.ai.interval-seconds` / `microjainslee.ai.timeout-seconds` | `60` / `15` | |
| `microjainslee.ai.confidence-threshold` | `0.70` | |
| `microjainslee.ai.action-cooldown-seconds` | `300` | |
| `JAINSLEE_DEPLOYMENT_CONFIG` or `-Djainslee.deployment.config` | none | Path of the deployment YAML (`jainslee-ms`) |
| `-Djainslee.deployment.resource` | `deployment.yml` | The same from the class path |
| `JAINSLEE_NODE_ID` or `-Djainslee.node-id` | none | This node in that YAML |

The `microjainslee.ai.*` keys are read by the application and handed to
`AIAgentConfig.fromProperties`. Keys of a single RA (e.g. `zalo.*`) are in the README of that RA.

---

## Architecture

<p align="center"><img src="docs/images/micro-jainslee-architecture.svg" alt="micro-jainslee Architecture" width="880"/></p>

Core modules:


| Module               | What                                                                           |
| -------------------- | ------------------------------------------------------------------------------ |
| `jainslee-api`       | Public API: `Sbb`, `SleeEvent`, `ActivityContextInterface`, 3-port RA contract |
| `jainslee-core`      | Engine: `MicroSleeContainer`, `EventRouter` (Disruptor), entity pool, IES      |
| `jainslee-ra-spi`    | RA SPI: `AbstractResourceAdaptor`, lifecycle state machine                     |
| `jainslee-scheduler` | `HashedWheelTimer` — SLEE timer facility                                       |
| `jainslee-apt`       | Annotation processor — generates `sbb-index.properties`                        |
| `jainslee-codegen`   | Javassist — generates concrete SBB classes for CMP fields                      |
| `jainslee-tx`        | JTA — Narayana transaction manager (optional)                                  |
| `jainslee-cluster`   | Infinispan/JGroups clustering (optional)                                       |
| `adapter-quarkus`    | ★ Quarkus CDI extension (main target)                                          |
| `adapter-springboot` | Spring Boot adapter (low priority)                                             |


### Telemetry & Self-Healing (`jainslee-telemetry`)

Zero-CPU passive telemetry engine: SbbCollector, RaCollector, ErrorCollector,
ResourceMonitor, SpunkDetector, StaleDetector, AlarmEngine, AutoReconfigEngine.
Prometheus metrics. Steampunk dashboard GUI.

| Module | Description |
|--------|-------------|
| `jainslee-telemetry` | TelemetryPort API + Micrometer implementation (SBB stats, RA stats, error tracking, CPU/memory monitoring, spunk detection, auto-reconfig on memory/load/error thresholds) |
| `jainslee-monitor` | Steampunk dashboard GUI (single index.html + telemetry.js, served via Vert.x StaticHandler) |

| Feature | Description |
|---------|-------------|
| SBB Collection | Events/sec, latency (avg/p99), error count, per-type breakdown |
| RA Collection | State, port, events fired, commands received |
| Error Tracking | Ring buffer (1000), error rate by type, storm detection |
| Resource Monitor | RAM (Runtime), CPU + open-FDs via /proc (Linux), threads; lazy capture on read — no daemon thread, no timer, no MXBean |
| Spunk Detection | Anomalous SBB: blocking >100ms, mem spike >100MB |
| Stale Detection | Entity idle >5min warning, >30min auto-release |
| Alarm Engine | INFO/WARNING/CRITICAL/FATAL, acknowledge, history |
| Auto-Reconfig ⚡ | Detect &amp; alarm: heap>95% → guarded `System.gc()` + CRITICAL alarm; heap>85% / CPU>80% / load-spike 3× / error-storm → raise alarm (pool/thread actuation is opt-in, not automatic) |

```bash
# Access telemetry dashboard
open http://localhost:8090/telemetry/

# Prometheus metrics
curl http://localhost:8090/api/telemetry/metrics

# Full snapshot
curl http://localhost:8090/api/telemetry/snapshot
```

> 📖 Full guide: [`docs/en/jainslee-telemetry.md`](docs/en/jainslee-telemetry.md) · Dashboard: [`docs/en/telemetry-gui.md`](docs/en/telemetry-gui.md)


---

## Event routing — how SBBs receive events

```java
// Bootstrap: declare what goes where
container.registerSbbType(RegistrationSbb.class, RegistrationSbb::new);
container.createIesDispatcher();
container.mapEventToSbb(SipRegisterEvent.class, "RegistrationSbb");

// RA: fire event on a new REGISTER
bootstrapPort.fireEvent(new SipRegisterEvent(...), activityHandle, null);

// Internally:
//   1. EventRouter looks up SipRegisterEvent → ["RegistrationSbb"]
//   2. Allocates entity from pool (VirtualThread #42)
//   3. @InjectRa injects SipServletRaEndpoint → sipRa field
//   4. RegistrationSbb.onEvent(event, aci)
```

For stateful sessions (USSD multi-turn, SIP dialogs), use Initial Event Selector:

```java
@InitialEventSelect(name = "ussd-session")
public InitialEventSelectResult select(InitialEventSelectCondition c) {
    if (c.getEvent() instanceof UssdBeginEvent e)
        return InitialEventSelectResult.forSession(e.msisdn(), true);
    // All events with same msisdn → same entity
    return InitialEventSelectResult.empty();
}
```

> 📖 Full guide: [`docs/en/junior-dev-guide.md`](docs/en/junior-dev-guide.md)

---

## Documentation


| Guide                                                          | For                                          |
| -------------------------------------------------------------- | -------------------------------------------- |
| [`junior-dev-guide.md`](docs/en/junior-dev-guide.md)           | First read — architecture, build, event flow |
| [`sbb-guide.md`](docs/en/sbb-guide.md)                         | Writing Service Building Blocks              |
| [`ra-guide.md`](docs/en/ra-guide.md)                           | Writing Resource Adaptors (3-port contract)  |
| [`app-guide.md`](docs/en/app-guide.md)                         | Wiring SBB + RA into a complete app          |
| [`sip-servlet-doc-guide.md`](docs/en/sip-servlet-doc-guide.md) | SIP REGISTER event flow trace                |
| [`run-testcase-100k-sbb.md`](docs/en/run-testcase-100k-sbb.md) | 100K SBB stress test report                  |


### RA design docs


| RA  | Design                                                                                               |
| --- | ---------------------------------------------------------------------------------------------------- |
| SIP | [`DESIGN_en.md`](vendor-ras/ra-sip-servlet/DESIGN_en.md) — 19 events, 10 commands, DNS SRV, STUN/ICE |


---

## License

**Dual-licensed:** GPLv3 (Section A) for open-source use, or Commercial License (Section B) for proprietary deployment.

> Maintained by [Tran Nhan (nhanth87)](mailto:nhanth87@gmail.com)

