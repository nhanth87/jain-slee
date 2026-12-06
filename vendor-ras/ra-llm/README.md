# ra-llm — outbound LLM chat completions

3-port RA (`RaEndpointPort` + `RaCommandPort`) for the OpenAI-compatible
`POST {baseUrl}/chat/completions` dialect. Transport stays inside the RA (architecture
rule): SBBs send `ChatCompletionCommand`, never open HTTP clients.

| Class | Role |
|---|---|
| `LlmRaEndpoint` | WRAPPER: `RaEndpointPort` + `RaCommandPort`; lifecycle (`activate` → `setBootstrap` → `doConfigure` → `doStart`) and dispatch of `LlmCommand`; status accessors forward to the delegate |
| `LlmResourceAdaptor` | DELEGATE: `LlmTransport`, concurrency cap, circuit breaker, virtual-thread executor, reply-future / event delivery |
| `command/LlmCommand` | sealed `OutboundCommand`, permits `ChatCompletionCommand` |

```java
LlmConfig cfg = LlmConfig.of("http://127.0.0.1:11434/v1", "", "qwen2.5:7b");   // Ollama
LlmRaEndpoint llm = new LlmRaEndpoint(cfg);
container.registerRa(llm, llm);                                                // name "llm-ra"

// in the SBB
@InjectRa(name = "llm-ra") private volatile RaCommandPort llm;
CompletableFuture<ChatCompletionResult> reply = new CompletableFuture<>();
llm.sendCommand(ChatCompletionCommand.of(reqId,
        List.of(ChatMessage.system("..."), ChatMessage.user(question)), reply));
ChatCompletionResult r = reply.get(budgetMs, MILLISECONDS);   // never throws inside the RA
if (r.ok()) { ... } else { /* r.status(): ERROR | TIMEOUT | UNAVAILABLE | NOT_CONFIGURED */ }
```

Event mode: `ChatCompletionCommand.fireAndEvent(reqId, messages)` → the RA fires
`ChatCompletionEvent` on activity `reqId` through its `RaBootstrapPort`.

| Behaviour | Rule |
|---|---|
| Budget | `LlmConfig.timeout` on the HTTP request **and** the call future |
| Overload | > `maxConcurrent` in flight → `UNAVAILABLE` immediately (no queue) |
| Circuit | `circuitOpenAfter` consecutive ERROR/TIMEOUT → shed for `circuitRetry`, then one trial |
| Status | `isEndpointReady()` = last real call succeeded; `isActive()` is lifecycle only |
| Secrets | `LlmConfig.toString()` never prints the API key |

Build: `mvn -o -f vendor-ras/ra-llm/pom.xml install` (JDK 25 via mise).
