package online.putl.harness.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import online.putl.harness.model.content.*;
import online.putl.harness.model.event.ModelEvent;
import online.putl.harness.model.message.*;
import online.putl.harness.model.openai.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static online.putl.harness.model.ModelTransportException.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(12)
class OpenAiChatModelAdapterTest {
    private static final ModelRef MODEL = new ModelRef("test-gateway", "test-model");
    private static final String SIMPLE = """
            {"id":"resp","model":"concrete-model","choices":[{"index":0,
            "message":{"role":"assistant","content":"你好"},"finish_reason":"stop"}],
            "usage":{"prompt_tokens":17,"completion_tokens":9,
            "prompt_tokens_details":{"cached_tokens":0},"completion_tokens_details":{"reasoning_tokens":4}}}
            """;

    private static ModelClient client(LocalModelServer server) {
        return ModelClient.of(MODEL, new OpenAiChatModelAdapter(server.endpoint(), "local-test-token"));
    }

    private static ModelTransportException failure(ModelCall call) {
        var exception = assertThrows(ModelException.class, call::result);
        return assertInstanceOf(ModelTransportException.class, exception.getCause());
    }

    @Test void sendsCompleteToolHistoryAndOptionsAndReturnsJsonWithoutFakeDeltas() throws Exception {
        try (var server = LocalModelServer.reply(200, "application/json", SIMPLE)) {
            var call = new ToolCallBlock("c1", "read", JsonObject.of(Map.of("id", "A")));
            var prior = new AssistantMessage(List.of(TextBlock.of("查找"), call), StopReason.TOOL_USE);
            var request = ModelRequest.builder().system("system")
                    .user(TextBlock.of("看图"), ImageBlock.base64("image/png", "AQI="))
                    .message(prior).message(ToolResultMessage.success(call, "data"))
                    .tool(ToolDefinition.of("read", "Read", Map.of("type", "object", "required", List.of("id"))))
                    .options(GenerationOptions.builder().temperature(0.5).topP(0.7).maxOutputTokens(77)
                            .stopSequences("end").reasoningEffort("low").toolChoice(GenerationOptions.ToolChoice.AUTO)
                            .responseFormat(GenerationOptions.ResponseFormat.JSON_OBJECT).build())
                    .build();
            var base = new OpenAiChatModelAdapter(server.endpoint(), "local-test-token");
            var adapter = base.withStreaming(false).withTextWithToolCall(true);
            assertTrue(base.capabilities().streaming());
            assertFalse(base.capabilities().textWithToolCall());
            assertTrue(adapter.capabilities().textWithToolCall());
            var model = ModelClient.of(MODEL, adapter);
            var events = new ArrayList<ModelEvent>();
            var result = model.generate(request).onEvent(events::add).result();
            assertEquals(List.of(new ModelEvent.Started(), new ModelEvent.Completed(result)), events);
            assertEquals("你好", result.text());
            assertEquals(StopReason.STOP, result.stopReason());
            assertTrue(result.response().matches("test-gateway", "openai-completions", "concrete-model"));
            assertEquals("resp", result.response().responseId().orElseThrow());
            assertEquals(17, result.usage().inputTokens().orElseThrow());
            assertEquals(9, result.usage().outputTokens().orElseThrow());
            assertEquals(4, result.usage().reasoningTokens().orElseThrow());
            assertEquals(0, result.usage().cacheReadTokens().orElseThrow());
            assertTrue(result.usage().cacheWriteTokens().isEmpty());

            var received = server.received();
            assertEquals("POST", received.method());
            assertEquals("Bearer local-test-token", received.headers().getFirst("Authorization"));
            var body = received.body();
            assertFalse(body.path("stream").asBoolean(true));
            assertFalse(body.has("stream_options"));
            assertEquals("test-model", body.get("model").textValue());
            assertEquals("system", body.at("/messages/0/role").textValue());
            assertEquals("data:image/png;base64,AQI=", body.at("/messages/1/content/1/image_url/url").textValue());
            assertEquals("查找", body.at("/messages/2/content").textValue());
            var args = body.at("/messages/2/tool_calls/0/function/arguments").textValue();
            assertEquals("A", new ObjectMapper().readTree(args).get("id").textValue());
            assertEquals("tool", body.at("/messages/3/role").textValue());
            assertEquals("c1", body.at("/messages/3/tool_call_id").textValue());
            assertEquals("data", body.at("/messages/3/content").textValue());
            assertEquals("id", body.at("/tools/0/function/parameters/required/0").textValue());
            assertEquals(77, body.get("max_completion_tokens").intValue());
            assertEquals(0.5, body.get("temperature").doubleValue());
            assertEquals(0.7, body.get("top_p").doubleValue());
            assertEquals("low", body.get("reasoning_effort").textValue());
            assertEquals("end", body.at("/stop/0").textValue());
            assertEquals("auto", body.get("tool_choice").textValue());
            assertEquals("json_object", body.at("/response_format/type").textValue());
        }
    }

    @Test void assemblesTwoInterleavedToolsAndKeepsTheirArgumentsOutOfAnswerText() throws Exception {
        var sse = """
                : heartbeat

                data: {"id":"r","model":"real","choices":[{"index":0,
                data: "delta":{"role":"assistant","content":"处理","reasoning_content":"private"}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"one","type":"function","function":{"name":"read","arguments":"{\\"id\\":"}},{"index":1,"id":"two","function":{"name":"search","arguments":"{\\"q\\":["}}]}}]}

                data: {"choices":[{"delta":{"content":"中","tool_calls":[{"index":1,"function":{"arguments":"1,null,{\\"k\\":true}]}"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"B\\"}"}}]},"finish_reason":"tool_calls"}]}

                data: {"choices":[],"usage":{"prompt_tokens":20,"completion_tokens":11}}

                data: [DONE]

                """;
        try (var server = LocalModelServer.reply(200, "text/event-stream", sse)) {
            var events = new ArrayList<ModelEvent>();
            var answer = new StringBuilder();
            var result = client(server).generate("go").onEvent(events::add).onText(answer::append).result();

            assertEquals("处理中", result.text());
            assertEquals(result.text(), answer.toString());
            assertEquals(StopReason.TOOL_USE, result.stopReason());
            assertEquals(Usage.of(20, 11), result.usage());
            assertEquals(3, result.content().size());
            assertEquals("B", result.toolCalls().get(0).arguments().values().get("id"));
            assertEquals("two", result.toolCalls().get(1).id());
            assertEquals(Arrays.asList(1, null, Map.of("k", true)),
                    result.toolCalls().get(1).arguments().values().get("q"));
            assertEquals(List.of(1, 2, 2, 1), events.stream().filter(ModelEvent.ToolArgumentsDelta.class::isInstance)
                    .map(ModelEvent.ToolArgumentsDelta.class::cast).map(ModelEvent.ToolArgumentsDelta::index).toList());
            assertEquals(3, events.stream().filter(ModelEvent.BlockCompleted.class::isInstance).count());
            assertSame(result, ((ModelEvent.Completed) events.get(events.size() - 1)).message());
            var body = server.received().body();
            assertTrue(body.get("stream").booleanValue());
            assertTrue(body.at("/stream_options/include_usage").booleanValue());
        }
    }

    @Test void preservesInvalidArgumentsAndNeverTreatsTruncationAsAToolRequest() throws Exception {
        var data = """
                {"choices":[{"message":{"content":null,"tool_calls":[{"id":"x","type":"function",
                "function":{"name":"edit","arguments":"{\\"id\\":1,\\"id\\":2}"}}]},"finish_reason":"tool_calls"}]}
                """;
        try (var server = LocalModelServer.reply(200, "application/json", data)) {
            var result = client(server).generate("go").result();
            assertEquals(StopReason.TOOL_USE, result.stopReason());
            assertTrue(result.toolCalls().get(0).argumentsError().isPresent());
        }
        var truncated = data.replace("\"finish_reason\":\"tool_calls\"", "\"finish_reason\":\"length\"");
        try (var server = LocalModelServer.reply(200, "application/json", truncated)) {
            assertEquals(StopReason.LENGTH, client(server).generate("go").result().stopReason());
        }
    }

    @Test void handlesRouteCompatibilityConstraintsAndRefreshesCredentials() throws Exception {
        try (var server = LocalModelServer.reply(200, "application/json", SIMPLE)) {
            var key = new AtomicReference<>("token-one");
            var options = new OpenAiChatOptions(new ModelCapabilities(true, false, false, false), false, true);
            var adapter = new OpenAiChatModelAdapter(HttpClient.newHttpClient(), server.endpoint(), key::get,
                    Duration.ofSeconds(4), options);
            var client = ModelClient.of(MODEL, adapter);
            var request = ModelRequest.builder().user("go")
                    .options(GenerationOptions.builder().maxOutputTokens(77).build()).build();
            client.generate(request).result();
            var first = server.received();
            assertEquals("Bearer token-one", first.headers().getFirst("Authorization"));
            assertEquals(77, first.body().get("max_tokens").intValue());
            assertFalse(first.body().has("stream_options"));
            key.set("token-two");
            client.generate(request).result();
            assertEquals("Bearer token-two", server.received().headers().getFirst("Authorization"));
            var image = ModelRequest.builder().user(ImageBlock.base64("image/png", "AQI=")).build();
            assertEquals(CONFIGURATION, failure(client.generate(image)).kind());
            assertEquals(0, server.pending());
        }
    }

    @Test void errorsDoNotExposeCredentialsBodiesOrPartialTools() throws Exception {
        try (var server = LocalModelServer.reply(429, "application/json", "secret-request-data")) {
            var error = failure(client(server).generate("private"));
            assertEquals(HTTP, error.kind());
            assertEquals(429, error.status().orElseThrow());
            assertFalse(error.toString().contains("secret"));
            assertFalse(error.toString().contains("local-test-token"));
            assertNull(error.getCause());
        }
        for (var bad : List.of("data: {secret}\n\n", "data: {\"error\":{\"message\":\"secret\"}}\n\n",
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n", "data: [DONE]\n\n")) {
            try (var server = LocalModelServer.reply(200, "text/event-stream", bad)) {
                var error = failure(client(server).generate("go"));
                assertEquals(PROTOCOL, error.kind());
                assertFalse(error.toString().contains("secret"));
                assertNull(error.getCause());
            }
        }
    }

    @Test void rejectsUnsupportedReplayDataBeforeSendingItAndForbidsFollowingRedirects() throws Exception {
        try (var server = LocalModelServer.reply(200, "application/json", SIMPLE)) {
            var model = client(server);
            var summary = new AssistantMessage(
                    List.of(new ReasoningSummaryBlock("summary"), TextBlock.of("answer")), StopReason.STOP);
            var request = ModelRequest.builder().user("go").message(summary).user("continue").build();
            assertEquals(CONFIGURATION, failure(model.generate(request)).kind());
            var info = new ResponseInfo(Optional.of(MODEL.provider()), Optional.of("openai-completions"),
                    Optional.of(MODEL.model()), Optional.empty(), Optional.empty(), Map.of(0, "signature"));
            var signed = new AssistantMessage(List.of(TextBlock.of("text")), StopReason.STOP, Usage.unknown(), info);
            var replay = ModelRequest.builder().user("go").message(signed).user("continue").build();
            assertEquals(CONFIGURATION, failure(model.generate(replay)).kind());
            assertEquals(0, server.pending());

            var redirects = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
            assertThrows(IllegalArgumentException.class, () -> new OpenAiChatModelAdapter(
                    redirects, server.endpoint(), () -> "token", Duration.ofSeconds(5), OpenAiChatOptions.defaults()));
        }
    }

    @Test void keepsAStableContentIndexWhenToolsStartBeforeAnswerText() throws Exception {
        var sse = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"x","function":{"name":"read","arguments":"{}"}}]}}]}

                data: {"choices":[{"delta":{"content":"正文"}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"y","function":{"name":"scan","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """;
        try (var server = LocalModelServer.reply(200, "text/event-stream", sse)) {
            var events = new ArrayList<ModelEvent>();
            var message = client(server).generate("go").onEvent(events::add).result();
            assertEquals(TextBlock.of("正文"), message.content().get(1));
            assertEquals(List.of("x", "y"), message.toolCalls().stream().map(ToolCallBlock::id).toList());
            assertEquals(List.of(0, 2), events.stream().filter(ModelEvent.ToolArgumentsDelta.class::isInstance)
                    .map(ModelEvent.ToolArgumentsDelta.class::cast).map(ModelEvent.ToolArgumentsDelta::index).toList());
            assertTrue(events.contains(new ModelEvent.TextDelta(1, "正文")));
        }
    }

    @Test void cancellationUnblocksBothHeaderWaitAndMidStreamRead() throws Exception {
        for (boolean afterHeaders : List.of(false, true)) {
            var waiting = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try (var server = new LocalModelServer(exchange -> {
                if (afterHeaders) {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                } else {
                    waiting.countDown();
                }
                try { release.await(7, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            })) {
                var events = new CopyOnWriteArrayList<ModelEvent>();
                var call = client(server).generate("go").onText(text -> waiting.countDown()).onEvent(events::add);
                var future = CompletableFuture.supplyAsync(call::result);
                try {
                    assertTrue(waiting.await(3, TimeUnit.SECONDS));
                    call.cancel();
                    var error = assertThrows(ExecutionException.class, () -> future.get(3, TimeUnit.SECONDS));
                    assertInstanceOf(CancellationException.class, error.getCause());
                    assertEquals(new ModelEvent.Failed(ModelEvent.Failure.CANCELLED), events.get(events.size() - 1));
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test void timeoutAlsoAppliesAfterHeaders() throws Exception {
        var release = new CountDownLatch(1);
        try (var server = new LocalModelServer(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        })) {
            var adapter = new OpenAiChatModelAdapter(HttpClient.newHttpClient(), server.endpoint(), () -> "",
                    Duration.ofMillis(400), OpenAiChatOptions.defaults());
            try {
                assertEquals(TIMEOUT, failure(ModelClient.of(MODEL, adapter).generate("go")).kind());
            } finally {
                release.countDown();
            }
        }
    }
}
