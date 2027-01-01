package online.putl.harness.model;

import online.putl.harness.model.anthropic.AnthropicMessagesModelAdapter;
import online.putl.harness.model.content.*;
import online.putl.harness.model.event.ModelEvent;
import online.putl.harness.model.message.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;

import static online.putl.harness.model.ModelTransportException.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class AnthropicMessagesModelAdapterTest {
    private static final ModelRef MODEL = new ModelRef("test-anthropic", "example-model");
    private static final String RESPONSE = """
            {"type":"message","id":"id-1","model":"resolved-model","role":"assistant",
             "content":[{"type":"text","text":"查找"},
             {"type":"tool_use","name":"read","id":"r1","input":{"id":"A"}},
             {"type":"tool_use","name":"read","id":"r2","input":{"id":"B"}}],
             "stop_reason":"tool_use","usage":{"input_tokens":13,"output_tokens":7}}
            """;

    private static ModelClient client(LocalModelServer server, boolean streaming) {
        var adapter = new AnthropicMessagesModelAdapter(server.endpoint(), "test-credential");
        return ModelClient.of(MODEL, adapter.withStreaming(streaming));
    }

    @Test void replaysMixedMessagesAndGroupsPairedToolResultsWithoutLosingErrorsOrImages() throws Exception {
        try (var server = LocalModelServer.reply(200, "application/json", RESPONSE)) {
            var client = client(server, false);
            assertTrue(client.capabilities().textWithToolCall());
            assertFalse(client.capabilities().streaming());
            var request = ModelRequest.builder().system("instructions").user("compare")
                    .tool(ToolDefinition.of("read", "Read", Map.of("type", "object")))
                    .options(GenerationOptions.builder().maxOutputTokens(310)
                            .toolChoice(GenerationOptions.ToolChoice.REQUIRED).build()).build();
            var message = client.generate(request).result();
            assertEquals("查找", message.text());
            assertTrue(message.response().matches("test-anthropic", "anthropic-messages", "resolved-model"));
            assertEquals(Usage.of(13, 7), message.usage());
            assertEquals(StopReason.TOOL_USE, message.stopReason());
            assertEquals("A", message.toolCalls().get(0).arguments().get("id"));
            assertEquals("B", message.toolCalls().get(1).arguments().get("id"));
            var sent = server.received();
            assertEquals("test-credential", sent.headers().getFirst("x-api-key"));
            assertEquals("2023-06-01", sent.headers().getFirst("anthropic-version"));
            assertNull(sent.headers().getFirst("Authorization"));
            assertEquals("instructions", sent.body().at("/system/0/text").textValue());
            assertEquals("user", sent.body().at("/messages/0/role").textValue());
            assertEquals(310, sent.body().get("max_tokens").intValue());
            assertEquals("any", sent.body().at("/tool_choice/type").textValue());
            assertEquals("object", sent.body().at("/tools/0/input_schema/type").textValue());

            var replay = ModelRequest.builder().messages(request.messages()).message(message)
                    .message(ToolResultMessage.error(message.toolCalls().get(1), "not found"))
                    .message(new ToolResultMessage("r1", "read", List.of(ImageBlock.base64("image/png", "AQI=")), false))
                    .build();
            client.generate(replay).result();
            var body = server.received().body();
            assertEquals(4096, body.get("max_tokens").intValue());
            assertEquals(3, body.get("messages").size());
            assertEquals("查找", body.at("/messages/1/content/0/text").textValue());
            assertEquals("A", body.at("/messages/1/content/1/input/id").textValue());
            assertEquals("B", body.at("/messages/1/content/2/input/id").textValue());
            assertEquals("user", body.at("/messages/2/role").textValue());
            assertEquals("r2", body.at("/messages/2/content/0/tool_use_id").textValue());
            assertTrue(body.at("/messages/2/content/0/is_error").booleanValue());
            assertEquals("AQI=", body.at("/messages/2/content/1/content/0/source/data").textValue());
        }
    }

    @Test void streamsOrderedBlocksAndMergesCumulativeUsage() throws Exception {
        String stream = """
                event: message_start
                data: {"type":"message_start","message":{"role":"assistant","content":[],"id":"r","model":"resolved","usage":{"input_tokens":21,"output_tokens":1,"cache_read_input_tokens":4,"cache_creation_input_tokens":3}}}

                event: ping
                data: {"type":"ping"}

                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"先"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"读稿"}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"u","name":"read","input":{}}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"id\\":"}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\\"A\\"}"}}

                data: {"type":"content_block_stop","index":1}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":8}}

                data: {"type":"message_stop"}

                """;
        try (var server = LocalModelServer.reply(200, "text/event-stream", stream)) {
            var events = new ArrayList<ModelEvent>();
            var text = new StringBuilder();
            var message = client(server, true).generate("go").onText(text::append).onEvent(events::add).result();
            assertEquals("先读稿", text.toString());
            assertEquals(text.toString(), message.text());
            assertEquals("A", message.toolCalls().get(0).arguments().get("id"));
            assertEquals(StopReason.TOOL_USE, message.stopReason());
            assertEquals(21, message.usage().inputTokens().orElseThrow());
            assertEquals(8, message.usage().outputTokens().orElseThrow());
            assertEquals(4, message.usage().cacheReadTokens().orElseThrow());
            assertEquals(3, message.usage().cacheWriteTokens().orElseThrow());
            assertEquals(2, events.stream().filter(ModelEvent.BlockCompleted.class::isInstance).count());
            assertEquals(2, events.stream().filter(ModelEvent.ToolArgumentsDelta.class::isInstance).count());
        }
    }

    @Test void refusesUnrepresentableRequestsAndUnrecognizedResponseBlocks() throws Exception {
        var hidden = RESPONSE.replace("\"type\":\"text\"", "\"type\":\"thinking\"");
        try (var server = LocalModelServer.reply(200, "application/json", hidden)) {
            var client = client(server, false);
            for (var request : List.of(
                    ModelRequest.builder().user("go").system("late instructions").build(),
                    ModelRequest.builder().user("go").message(new AssistantMessage(
                            List.of(new ReasoningSummaryBlock("summary"), TextBlock.of("text")), StopReason.STOP)).build(),
                    ModelRequest.builder().user("go").options(GenerationOptions.builder().reasoningEffort("low").build()).build(),
                    ModelRequest.builder().user("go").options(GenerationOptions.builder()
                            .responseFormat(GenerationOptions.ResponseFormat.JSON_OBJECT).build()).build())) {
                var error = assertThrows(ModelException.class, () -> client.generate(request).result());
                assertEquals(CONFIGURATION, assertInstanceOf(ModelTransportException.class, error.getCause()).kind());
            }
            assertEquals(0, server.pending());
            var error = assertThrows(ModelException.class, () -> client.generate("go").result());
            assertEquals(PROTOCOL, assertInstanceOf(ModelTransportException.class, error.getCause()).kind());
        }
    }

    @Test void rejectsCorruptOrIncompleteStreams() throws Exception {
        for (String data : List.of("{\"type\":\"error\"}", "{\"type\":\"message_stop\"}",
                "{\"type\":\"content_block_delta\",\"index\":0}", "[DONE]")) {
            try (var server = LocalModelServer.reply(200, "text/event-stream", "data: " + data + "\n\n")) {
                var error = assertThrows(ModelException.class, () -> client(server, true).generate("go").result());
                assertEquals(PROTOCOL, assertInstanceOf(ModelTransportException.class, error.getCause()).kind());
            }
        }
    }
}
