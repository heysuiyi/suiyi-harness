package online.putl.harness.model.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import online.putl.harness.model.*;
import online.putl.harness.model.content.*;
import online.putl.harness.model.event.ModelEvent;
import online.putl.harness.model.internal.HttpModelTransport;
import online.putl.harness.model.internal.ProviderJson;
import online.putl.harness.model.message.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

import static online.putl.harness.model.internal.ProviderJson.*;

/** Messages streams bracket each block, then send cumulative final usage and a message_stop event. */
final class MessagesResponse implements HttpModelTransport.Decoder {
    private final ModelRef route;
    private final ModelOutput output;
    private final List<AssistantBlock> blocks = new ArrayList<>();
    private ResponseInfo info;
    private Usage usage = Usage.unknown();
    private StopReason reason;
    private JsonNode current;
    private final StringBuilder value = new StringBuilder();
    private boolean ended;

    MessagesResponse(ModelRef route, ModelOutput output) {
        this.route = route;
        this.output = output;
    }

    @Override public AssistantMessage decode(InputStream body, boolean streaming) throws IOException {
        if (streaming) {
            events(body, this::event);
            if (!ended) throw invalid();
        } else {
            var message = read(body);
            start(message);
            for (var block : message.get("content")) {
                beginBlock(block, false);
                endBlock();
            }
            stop(message);
        }
        if (reason == StopReason.ERROR) info = info.withError("Output blocked by model provider");
        return new AssistantMessage(blocks, reason, usage, info);
    }

    private boolean event(JsonNode event) throws IOException {
        switch (text(event.path("type"))) {
            case "ping" -> { }
            case "message_start" -> {
                var message = event.path("message");
                start(message);
                if (!message.get("content").isEmpty()) throw invalid();
            }
            case "content_block_start" -> {
                checkIndex(event);
                beginBlock(event.path("content_block"), true);
            }
            case "content_block_delta" -> {
                checkIndex(event);
                if (current == null) throw invalid();
                var delta = event.path("delta");
                if (isText() && "text_delta".equals(delta.path("type").textValue())) {
                    appendText(text(delta.path("text")));
                } else if (!isText() && "input_json_delta".equals(delta.path("type").textValue())) {
                    if (!current.get("input").isEmpty()) throw invalid();
                    var part = text(delta.path("partial_json"));
                    value.append(part);
                    if (!part.isEmpty()) output.emit(new ModelEvent.ToolArgumentsDelta(blocks.size(), part));
                } else {
                    throw invalid();
                }
            }
            case "content_block_stop" -> {
                checkIndex(event);
                endBlock();
                output.emit(new ModelEvent.BlockCompleted(blocks.size() - 1, blocks.get(blocks.size() - 1)));
            }
            case "message_delta" -> {
                updateUsage(event.path("usage"));
                stop(event.path("delta"));
            }
            case "message_stop" -> {
                if (reason == null) throw invalid();
                ended = true;
            }
            default -> throw invalid();
        }
        return ended;
    }

    private void start(JsonNode message) throws IOException {
        if (info != null || !message.path("content").isArray()
                || !"assistant".equals(message.path("role").textValue())) throw invalid();
        info = new ResponseInfo(Optional.of(route.provider()), Optional.of(AnthropicMessagesModelAdapter.API),
                Optional.of(text(message.path("model"))), Optional.of(text(message.path("id"))),
                Optional.empty(), Map.of());
        updateUsage(message.path("usage"));
    }

    private void updateUsage(JsonNode node) throws IOException {
        if (node.isMissingNode()) return;
        if (!node.isObject()) throw invalid();
        usage = new Usage(measurement(node, "input_tokens", usage.inputTokens()),
                measurement(node, "output_tokens", usage.outputTokens()),
                measurement(node, "cache_read_input_tokens", usage.cacheReadTokens()),
                measurement(node, "cache_creation_input_tokens", usage.cacheWriteTokens()),
                OptionalLong.empty());
    }

    private static OptionalLong measurement(JsonNode usage, String field, OptionalLong previous) throws IOException {
        return usage.has(field) ? count(usage.get(field)) : previous;
    }

    private void checkIndex(JsonNode event) throws IOException {
        if (index(event.path("index")) != blocks.size()) throw invalid();
    }

    private void beginBlock(JsonNode block, boolean streaming) throws IOException {
        if (current != null || reason != null || info == null) throw invalid();
        current = block;
        value.setLength(0);
        switch (text(block.path("type"))) {
            case "text" -> {
                var initial = text(block.path("text"));
                if (streaming) appendText(initial);
                else value.append(initial);
            }
            case "tool_use" -> {
                if (!block.path("input").isObject()) throw invalid();
            }
            // Private thinking, redacted thinking and server tool blocks need dedicated replay support.
            default -> throw invalid();
        }
    }

    private boolean isText() { return "text".equals(current.path("type").textValue()); }

    private void appendText(String text) {
        value.append(text);
        if (!text.isEmpty()) output.emit(new ModelEvent.TextDelta(blocks.size(), text));
    }

    private void endBlock() throws IOException {
        if (current == null) throw invalid();
        if (isText()) {
            blocks.add(TextBlock.of(value.toString()));
        } else {
            var arguments = value.isEmpty() ? stringify(current.get("input")) : value.toString();
            blocks.add(ProviderJson.call(text(current.path("id")), text(current.path("name")), arguments));
        }
        current = null;
    }

    private void stop(JsonNode node) throws IOException {
        if (info == null || current != null || reason != null) throw invalid();
        reason = switch (text(node.path("stop_reason"))) {
            case "end_turn", "stop_sequence" -> StopReason.STOP;
            case "max_tokens", "model_context_window_exceeded" -> StopReason.LENGTH;
            case "tool_use" -> StopReason.TOOL_USE;
            case "refusal" -> StopReason.ERROR;
            default -> throw invalid();
        };
    }
}
