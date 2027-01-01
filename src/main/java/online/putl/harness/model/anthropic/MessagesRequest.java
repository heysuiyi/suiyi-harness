package online.putl.harness.model.anthropic;

import online.putl.harness.model.*;
import online.putl.harness.model.content.*;
import online.putl.harness.model.internal.ProviderJson;
import online.putl.harness.model.message.*;

import java.io.IOException;
import java.util.*;

final class MessagesRequest {
    private MessagesRequest() {}

    static byte[] encode(ModelRef model, ModelRequest request, ModelCapabilities capabilities, int defaultMaxTokens)
            throws IOException {
        var options = request.options();
        if (options.reasoningEffort().isPresent()
                || options.responseFormat().orElse(null) == GenerationOptions.ResponseFormat.JSON_OBJECT) {
            throw new IllegalArgumentException("Unsupported generation options");
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("model", model.model());
        body.put("stream", capabilities.streaming());
        body.put("max_tokens", options.maxOutputTokens().orElse(defaultMaxTokens));
        options.temperature().ifPresent(value -> body.put("temperature", value));
        options.topP().ifPresent(value -> body.put("top_p", value));
        if (!options.stopSequences().isEmpty()) body.put("stop_sequences", options.stopSequences());
        options.toolChoice().ifPresent(choice -> body.put("tool_choice", Map.of("type", switch (choice) {
            case REQUIRED -> "any";
            case NONE -> "none";
            case AUTO -> "auto";
        })));
        if (!request.tools().isEmpty()) {
            if (!capabilities.tools()) throw new IllegalArgumentException("Tools disabled");
            body.put("tools", request.tools().stream().map(tool -> Map.of("name", tool.name(),
                    "description", tool.description(), "input_schema", tool.parameters().values())).toList());
        }
        var messages = new ArrayList<Map<String, Object>>();
        var instructions = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> results = null;
        for (var message : request.messagesFor(model.provider(), AnthropicMessagesModelAdapter.API, model.model())) {
            if (message instanceof ToolResultMessage result) {
                if (results == null) {
                    results = new ArrayList<>();
                    messages.add(Map.of("role", "user", "content", results));
                }
                results.add(Map.of("type", "tool_result", "tool_use_id", result.toolCallId(),
                        "is_error", result.isError(), "content", data(result.content(), capabilities)));
                continue;
            }
            results = null;
            if (message instanceof SystemMessage system) {
                if (!messages.isEmpty()) throw new IllegalArgumentException("Expected leading system instructions");
                instructions.add(Map.of("type", "text", "text", system.content()));
            } else if (message instanceof UserMessage user) {
                messages.add(Map.of("role", "user", "content", data(user.content(), capabilities)));
            } else if (message instanceof AssistantMessage assistant) {
                ProviderJson.checkReplay(assistant);
                var parts = new ArrayList<>();
                for (var block : assistant.content()) {
                    if (block instanceof TextBlock text) {
                        parts.add(Map.of("type", "text", "text", text.text()));
                    } else if (block instanceof ToolCallBlock call) {
                        if (!capabilities.tools()) throw new IllegalArgumentException("Tool history disabled");
                        parts.add(Map.of("type", "tool_use", "id", call.id(), "name", call.name(),
                                "input", call.arguments().values()));
                    }
                }
                if (parts.isEmpty()) throw new IllegalArgumentException("No replayable assistant content");
                messages.add(Map.of("role", "assistant", "content", parts));
            }
        }
        if (!instructions.isEmpty()) body.put("system", instructions);
        if (messages.isEmpty()) throw new IllegalArgumentException("Missing conversational messages");
        body.put("messages", messages);
        return ProviderJson.encode(body);
    }

    private static List<Map<String, Object>> data(List<DataBlock> blocks, ModelCapabilities capabilities) {
        var parts = new ArrayList<Map<String, Object>>();
        for (var block : blocks) {
            if (block instanceof TextBlock text) {
                parts.add(Map.of("type", "text", "text", text.text()));
            } else if (block instanceof ImageBlock image) {
                if (!capabilities.images()) throw new IllegalArgumentException("Images disabled");
                parts.add(Map.of("type", "image", "source", Map.of("type", "base64",
                        "media_type", image.mediaType(), "data", image.data())));
            }
        }
        return parts;
    }
}
