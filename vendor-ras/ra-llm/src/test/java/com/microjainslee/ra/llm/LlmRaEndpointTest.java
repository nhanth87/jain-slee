/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.llm.command.ChatCompletionCommand;
import com.microjainslee.ra.llm.events.ChatCompletionEvent;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class LlmRaEndpointTest {

    private static final String OK_BODY = """
            {"model":"m1","choices":[{"message":{"role":"assistant","content":"xin chào [1]"},
             "finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":5}}""";

    private LlmRaEndpoint ra;

    private static LlmConfig cfg(int maxConcurrent, int openAfter, Duration retry, Duration timeout) {
        return new LlmConfig("llm-ra", "http://llm.test/v1", "k", "m1", timeout, 0.1, 256, maxConcurrent,
                openAfter, retry);
    }

    private static final class RecordingBootstrap implements RaBootstrapPort {
        final AtomicReference<SleeEvent> event = new AtomicReference<>();
        final AtomicReference<String> activity = new AtomicReference<>();
        final CountDownLatch fired = new CountDownLatch(1);

        @Override
        public ActivityHandle createActivityHandle(String id) {
            activity.set(id);
            return () -> id;
        }

        @Override
        public void fireEvent(SleeEvent e, ActivityHandle h, Address a) {
            event.set(e);
            fired.countDown();
        }
    }

    private ChatCompletionResult call(String id) throws Exception {
        CompletableFuture<ChatCompletionResult> f = new CompletableFuture<>();
        ra.sendCommand(ChatCompletionCommand.of(id, List.of(ChatMessage.user("hi")), f));
        return f.get(5, TimeUnit.SECONDS);
    }

    @After
    public void tearDown() {
        if (ra != null) {
            ra.deactivate();
        }
    }

    @Test
    public void okCompletionCarriesContentAndUsage() throws Exception {
        AtomicReference<String> sent = new AtomicReference<>();
        ra = new LlmRaEndpoint(cfg(4, 3, Duration.ofSeconds(30), Duration.ofSeconds(5)), (c, body) -> {
            sent.set(body);
            return OK_BODY;
        });
        ra.activate(new RecordingBootstrap());
        assertFalse("activation alone proves nothing about the endpoint", ra.isEndpointReady());

        ChatCompletionResult r = call("r1");
        assertEquals(ChatCompletionResult.Status.OK, r.status());
        assertEquals("xin chào [1]", r.content());
        assertEquals(12, r.promptTokens());
        assertEquals(5, r.completionTokens());
        assertEquals("stop", r.finishReason());
        assertTrue(sent.get().contains("\"model\":\"m1\""));
        assertTrue(sent.get().contains("\"max_tokens\":256"));
        assertTrue(ra.isEndpointReady());
    }

    @Test
    public void notConfiguredNeverCallsOut() throws Exception {
        ra = new LlmRaEndpoint(LlmConfig.of("", "", ""), (c, b) -> {
            throw new AssertionError("must not call");
        });
        ra.activate(new RecordingBootstrap());
        assertEquals(ChatCompletionResult.Status.NOT_CONFIGURED, call("r").status());
    }

    @Test
    public void inactiveRaShedsInsteadOfHanging() throws Exception {
        ra = new LlmRaEndpoint(cfg(4, 3, Duration.ofSeconds(30), Duration.ofSeconds(5)), (c, b) -> OK_BODY);
        assertEquals(ChatCompletionResult.Status.UNAVAILABLE, call("r").status());
    }

    @Test
    public void httpErrorIsAValueNotAnException() throws Exception {
        ra = new LlmRaEndpoint(cfg(4, 3, Duration.ofSeconds(30), Duration.ofSeconds(5)), (c, b) -> {
            throw new IOException("HTTP 500: boom");
        });
        ra.activate(new RecordingBootstrap());
        ChatCompletionResult r = call("r");
        assertEquals(ChatCompletionResult.Status.ERROR, r.status());
        assertTrue(r.error().contains("500"));
        assertFalse(ra.isEndpointReady());
    }

    @Test
    public void malformedBodyIsError() throws Exception {
        ra = new LlmRaEndpoint(cfg(4, 3, Duration.ofSeconds(30), Duration.ofSeconds(5)), (c, b) -> "{\"choices\":[]}");
        ra.activate(new RecordingBootstrap());
        assertEquals(ChatCompletionResult.Status.ERROR, call("r").status());
    }

    @Test
    public void slowEndpointTimesOut() throws Exception {
        ra = new LlmRaEndpoint(cfg(4, 3, Duration.ofSeconds(30), Duration.ofMillis(200)), (c, b) -> {
            Thread.sleep(3_000);
            return OK_BODY;
        });
        ra.activate(new RecordingBootstrap());
        long t0 = System.nanoTime();
        ChatCompletionResult r = call("r");
        assertEquals(ChatCompletionResult.Status.TIMEOUT, r.status());
        assertTrue("bounded wait", (System.nanoTime() - t0) / 1_000_000 < 2_000);
    }

    @Test
    public void circuitOpensAfterConsecutiveFailuresAndSheds() throws Exception {
        int[] calls = {0};
        ra = new LlmRaEndpoint(cfg(4, 2, Duration.ofMinutes(5), Duration.ofSeconds(5)), (c, b) -> {
            calls[0]++;
            throw new IOException("HTTP 503");
        });
        ra.activate(new RecordingBootstrap());
        call("a");
        call("b");
        assertTrue(ra.isCircuitOpen());
        ChatCompletionResult r = call("c");
        assertEquals(ChatCompletionResult.Status.UNAVAILABLE, r.status());
        assertEquals("open circuit does not call out", 2, calls[0]);
        assertEquals(1, ra.shedCount());
    }

    @Test
    public void halfOpenTrialClosesCircuitOnSuccess() throws Exception {
        boolean[] healthy = {false};
        ra = new LlmRaEndpoint(cfg(4, 1, Duration.ZERO, Duration.ofSeconds(5)), (c, b) -> {
            if (!healthy[0]) {
                throw new IOException("HTTP 503");
            }
            return OK_BODY;
        });
        ra.activate(new RecordingBootstrap());
        call("a");
        assertTrue(ra.isCircuitOpen());
        healthy[0] = true;
        assertEquals(ChatCompletionResult.Status.OK, call("b").status());
        assertFalse(ra.isCircuitOpen());
    }

    @Test
    public void concurrencyCapShedsExcess() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ra = new LlmRaEndpoint(cfg(1, 3, Duration.ofSeconds(30), Duration.ofSeconds(5)), (c, b) -> {
            release.await(5, TimeUnit.SECONDS);
            return OK_BODY;
        });
        ra.activate(new RecordingBootstrap());
        CompletableFuture<ChatCompletionResult> first = new CompletableFuture<>();
        ra.sendCommand(ChatCompletionCommand.of("a", List.of(ChatMessage.user("x")), first));
        ChatCompletionResult second = call("b");
        assertEquals(ChatCompletionResult.Status.UNAVAILABLE, second.status());
        release.countDown();
        assertEquals(ChatCompletionResult.Status.OK, first.get(5, TimeUnit.SECONDS).status());
    }

    @Test
    public void eventModeFiresOnTheRequestActivity() throws Exception {
        ra = new LlmRaEndpoint(cfg(4, 3, Duration.ofSeconds(30), Duration.ofSeconds(5)), (c, b) -> OK_BODY);
        RecordingBootstrap bp = new RecordingBootstrap();
        ra.activate(bp);
        ra.sendCommand(ChatCompletionCommand.fireAndEvent("conv-7", List.of(ChatMessage.user("x"))));
        assertTrue(bp.fired.await(5, TimeUnit.SECONDS));
        assertEquals("conv-7", bp.activity.get());
        ChatCompletionEvent ev = (ChatCompletionEvent) bp.event.get();
        assertNotNull(ev);
        assertTrue(ev.result().ok());
    }

    @Test
    public void configToStringNeverLeaksTheKey() {
        LlmConfig c = LlmConfig.of("http://x/v1/", "sk-secret", "m");
        assertFalse(c.toString().contains("sk-secret"));
        assertEquals("http://x/v1/chat/completions", c.completionsUrl());
    }
}
