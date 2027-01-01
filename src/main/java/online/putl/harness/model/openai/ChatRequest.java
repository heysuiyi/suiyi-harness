package online.putl.harness.model.openai;

import online.putl.harness.model.*;
import online.putl.harness.model.content.*;
import online.putl.harness.model.internal.ProviderJson;
import online.putl.harness.model.message.*;

import java.io.IOException;
import java.util.*;

final class ChatRequest {
    private ChatRequest() {}

    static byte[] encode(ModelRef model, ModelRequest request, OpenAiChatOptions options) throws IOException {
        var body = new LinkedHashMap<String, Object>();
        var capabilities = options.capabilities();
        body.put("model", model.model());
        body.put("stream", capabilities.streaming());
        if (capabilities.streaming() && options.includeStreamUsage()) {
            body.put("stream_options", Map.of("include_usage", true));
        }
        var messages = new ArrayList<Map<String, Object>>();
        for (var message : request.messagesFor(model.provider(), OpenAiChatModelAdapter.API, model.model())) {
            messages.add(encodeMessage(message, capabilities));
        }
        body.put("messages", messages);
        if (!request.tools().isEmpty()) {
            if (!capabilities.tools()) throw new IllegalArgumentException("Tools disabled");
            body.put("tools", request.tools().stream().map(tool -> Map.of(
                    "type", "function", "function", Map.of("name", tool.name(),
                            "description", tool.description(), "parameters", tool.parameters().values()))).toList());
        }
        var params = request.options();
        params.temperature().ifPresent(value -> body.put("temperature", value));
        params.topP().ifPresent(value -> body.put("top_p", value));
        params.maxOutputTokens().ifPresent(value ->
                body.put(options.useLegacyMaxTokens() ? "max_tokens" : "max_completion_tokens", value));
        params.reasoningEffort().ifPresent(value -> body.put("reasoning_effort", value));
        if (!params.stopSequences().isEmpty()) body.put("stop", params.stopSequences());
        params.toolChoice().ifPresent(value -> body.put("tool_choice", value.name().toLowerCase(Locale.ROOT)));
        params.responseFormat().ifPresent(value ->
                body.put("response_format", Map.of("type", value.name().toLowerCase(Locale.ROOT))));
        return ProviderJson.encode(body);
    }

    private static Map<String, Object> encodeMessage(Message message, ModelCapabilities capabilities)
            throws IOException {
        if (message instanceof SystemMessage system) return Map.of("role", "system", "content", system.content());
        if (message instanceof UserMessage user) {
            if (user.content().size() == 1 && user.content().get(0) instanceof TextBlock text) {
                return Map.of("role", "user", "content", text.text());
            }
            var parts = new ArrayList<>();
            for (var block : user.content()) {
                if (block instanceof TextBlock text) {
                    parts.add(Map.of("type", "text", "text", text.text()));
                } else if (block instanceof ImageBlock image) {
                    if (!capabilities.images()) throw new IllegalArgumentException("Images disabled");
                    var url = "data:" + image.mediaType() + ";base64," + image.data();
                    parts.add(Map.of("type", "image_url", "image_url", Map.of("url", url)));
                }
            }
            return Map.of("role", "user", "content", parts);
        }
        if (message instanceof ToolResultMessage result) {
            var data = new StringJoiner("\n");
            for (var block : result.content()) {
                if (!(block instanceof TextBlock text)) throw new IllegalArgumentException("Expected text tool result");
                data.add(text.text());
            }
            String content = result.isError() ? "Tool error: " + data : data.toString();
            return Map.of("role", "tool", "tool_call_id", result.toolCallId(), "content", content);
        }
        var assistant = (AssistantMessage) message;
        ProviderJson.checkReplay(assistant);
        if (!assistant.hasToolCalls()) return Map.of("role", "assistant", "content", assistant.text());
        if (!capabilities.tools()) throw new IllegalArgumentException("Tool history disabled");
        var calls = new ArrayList<>();
        for (var call : assistant.toolCalls()) {
            calls.add(Map.of("type", "function", "id", call.id(), "function", Map.of("name", call.name(),
                    "arguments", ProviderJson.stringify(call.arguments().values()))));
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("role", "assistant");
        result.put("content", assistant.text().isEmpty() ? null : assistant.text());
        result.put("tool_calls", calls);
        return result;
    }
}
