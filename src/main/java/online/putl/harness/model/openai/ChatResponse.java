package online.putl.harness.model.openai;

import com.fasterxml.jackson.databind.JsonNode;
import online.putl.harness.model.*;
import online.putl.harness.model.content.AssistantBlock;
import online.putl.harness.model.content.TextBlock;
import online.putl.harness.model.event.ModelEvent;
import online.putl.harness.model.internal.HttpModelTransport;
import online.putl.harness.model.internal.ProviderJson;
import online.putl.harness.model.message.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

import static online.putl.harness.model.internal.ProviderJson.*;

/** One completion, with a shared path for both a complete message and streamed deltas. */
final class ChatResponse implements HttpModelTransport.Decoder {
    private final ModelRef route;
    private final ModelOutput output;
    private final StringBuilder answer = new StringBuilder();
    private final List<FunctionCall> calls = new ArrayList<>();
    private int textIndex = -1;
    private String id;
    private String model;
    private StopReason stop;
    private Usage usage = Usage.unknown();

    ChatResponse(ModelRef route, ModelOutput output) {
        this.route = route;
        this.output = output;
    }

    @Override public AssistantMessage decode(InputStream body, boolean streaming) throws IOException {
        if (streaming) {
            events(body, data -> {
                accept(data, true);
                return false; // The OpenAI stream ends at [DONE], after any optional usage event.
            });
        } else {
            accept(read(body), false);
        }
        if (stop == null) throw invalid();
        var blocks = new ArrayList<AssistantBlock>();
        for (var call : calls) blocks.add(call.finish());
        if (textIndex >= 0) blocks.add(textIndex, TextBlock.of(answer.toString()));
        var info = new ResponseInfo(Optional.of(route.provider()), Optional.of(OpenAiChatModelAdapter.API),
                Optional.of(model == null ? route.model() : model), Optional.ofNullable(id),
                Optional.empty(), Map.of());
        if (stop == StopReason.ERROR) info = info.withError("Output blocked by model provider");
        return new AssistantMessage(blocks, stop, usage, info);
    }

    private void accept(JsonNode data, boolean streaming) throws IOException {
        if (data == null || !data.isObject() || data.hasNonNull("error")) throw invalid();
        if (data.hasNonNull("id")) id = consistent(id, text(data.get("id")));
        if (data.hasNonNull("model")) model = consistent(model, text(data.get("model")));
        if (data.hasNonNull("usage")) {
            var counts = data.get("usage");
            if (!counts.isObject()) throw invalid();
            usage = new Usage(count(counts.path("prompt_tokens")), count(counts.path("completion_tokens")),
                    count(counts.path("prompt_tokens_details").path("cached_tokens")), OptionalLong.empty(),
                    count(counts.path("completion_tokens_details").path("reasoning_tokens")));
        }
        var choices = data.path("choices");
        if (!choices.isArray()) throw invalid();
        if (streaming && choices.isEmpty()) return;
        if (stop != null || choices.size() != 1) throw invalid();
        var choice = choices.get(0);
        if (choice.has("index") && index(choice.get("index")) != 0) throw invalid();
        var message = choice.path(streaming ? "delta" : "message");
        if (!message.isObject() || (message.hasNonNull("role") && !"assistant".equals(message.path("role").asText()))
                || message.hasNonNull("function_call")) throw invalid();
        if (message.hasNonNull("content")) appendText(text(message.get("content")), streaming);
        if (message.hasNonNull("refusal")) appendText(text(message.get("refusal")), streaming);
        if (message.hasNonNull("tool_calls")) {
            var tools = message.get("tool_calls");
            if (!tools.isArray()) throw invalid();
            int ordinal = 0;
            for (var tool : tools) {
                int position = streaming ? index(tool.path("index")) : ordinal++;
                if (position >= 1024) throw invalid();
                while (calls.size() <= position) calls.add(new FunctionCall());
                int block = textIndex >= 0 && position >= textIndex ? position + 1 : position;
                calls.get(position).append(tool, streaming, block);
            }
        }
        if (choice.hasNonNull("finish_reason")) {
            stop = switch (text(choice.get("finish_reason"))) {
                case "stop" -> StopReason.STOP;
                case "length" -> StopReason.LENGTH;
                case "tool_calls" -> StopReason.TOOL_USE;
                case "content_filter" -> StopReason.ERROR;
                default -> throw invalid();
            };
        }
    }

    private void appendText(String delta, boolean streaming) {
        if (delta.isEmpty()) return;
        if (textIndex < 0) textIndex = calls.size();
        answer.append(delta);
        if (streaming) output.emit(new ModelEvent.TextDelta(textIndex, delta));
    }

    private static String consistent(String previous, String current) throws IOException {
        if (current.isBlank() || (previous != null && !previous.equals(current))) throw invalid();
        return current;
    }

    private final class FunctionCall {
        private final StringBuilder arguments = new StringBuilder();
        private String callId;
        private String name;

        void append(JsonNode tool, boolean streaming, int block) throws IOException {
            if (tool.hasNonNull("type") && !"function".equals(tool.get("type").textValue())) throw invalid();
            if (tool.hasNonNull("id")) callId = consistent(callId, text(tool.get("id")));
            var function = tool.path("function");
            if (!function.isObject()) throw invalid();
            if (function.hasNonNull("name")) name = consistent(name, text(function.get("name")));
            if (function.hasNonNull("arguments")) {
                var delta = text(function.get("arguments"));
                arguments.append(delta);
                if (streaming && !delta.isEmpty()) output.emit(new ModelEvent.ToolArgumentsDelta(block, delta));
            }
        }

        AssistantBlock finish() throws IOException {
            if (callId == null || name == null) throw invalid();
            return ProviderJson.call(callId, name, arguments.toString());
        }
    }
}
