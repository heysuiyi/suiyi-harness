package online.putl.harness.model;

import online.putl.harness.model.content.DataBlock;
import online.putl.harness.model.message.*;

import java.util.*;

/**
 * An immutable, ordered model input. Only definitions are sent to the provider.
 * A missing model uses the client's default. This snapshot owns no execution state.
 */
public record ModelRequest(Optional<ModelRef> model, List<Message> messages,
                           List<ToolDefinition> tools, GenerationOptions options) {
    public ModelRequest {
        Objects.requireNonNull(model);
        Objects.requireNonNull(options);
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
        if (messages.isEmpty()) throw new IllegalArgumentException("Missing messages");
        var names = new HashSet<String>();
        for (var tool : tools) {
            if (!names.add(tool.name())) throw new IllegalArgumentException("Duplicate tool name");
        }
        if (tools.isEmpty() && options.toolChoice().orElse(null) == GenerationOptions.ToolChoice.REQUIRED) {
            throw new IllegalArgumentException("Required tool choice needs an available tool");
        }
        checkExchanges(messages);
    }

    // Provider IDs are scoped to one assistant response. Completed history may name tools
    // that are no longer available. Never treat a historical call as a current grant.
    private static void checkExchanges(List<Message> messages) {
        var pending = new HashMap<String, String>();
        for (var message : messages) {
            if (message instanceof ToolResultMessage result) {
                if (!result.toolName().equals(pending.remove(result.toolCallId()))) {
                    throw new IllegalArgumentException("Unmatched tool result");
                }
                continue;
            }
            if (!pending.isEmpty()) throw new IllegalArgumentException("Interrupted tool exchange");
            if (message instanceof AssistantMessage assistant) {
                if (assistant.stopReason() == StopReason.ERROR || assistant.stopReason() == StopReason.ABORTED) {
                    throw new IllegalArgumentException("Failed responses cannot be replayed");
                }
                for (var call : assistant.toolCalls()) {
                    if (assistant.stopReason() != StopReason.TOOL_USE || call.argumentsError().isPresent()) {
                        throw new IllegalArgumentException("Incomplete tool call cannot be replayed");
                    }
                    pending.put(call.id(), call.name());
                }
            }
        }
        if (!pending.isEmpty()) throw new IllegalArgumentException("Missing tool results");
    }

    public static ModelRequest text(String text) { return builder().user(text).build(); }
    public static Builder builder() { return new Builder(); }

    /**
     * For adapter encoding after resolving the actual route. Strip opaque replay data on
     * mismatches without altering the original messages, tool IDs or content order.
     */
    public List<Message> messagesFor(String provider, String api, String model) {
        Objects.requireNonNull(provider);
        Objects.requireNonNull(api);
        Objects.requireNonNull(model);
        return messages.stream().map(message -> {
            if (!(message instanceof AssistantMessage assistant)) return message;
            var info = assistant.response();
            if ((info.signatures().isEmpty() && info.responseId().isEmpty())
                    || info.matches(provider, api, model)) return message;
            var portable = new ResponseInfo(info.provider(), info.api(), info.model(), Optional.empty(),
                    info.errorMessage(), Map.of());
            return new AssistantMessage(assistant.content(), assistant.stopReason(), assistant.usage(), portable);
        }).toList();
    }

    public static final class Builder {
        private ModelRef model;
        private final List<Message> messages = new ArrayList<>();
        private final List<ToolDefinition> tools = new ArrayList<>();
        private GenerationOptions options = GenerationOptions.builder().build();

        public Builder model(ModelRef value) { model = Objects.requireNonNull(value); return this; }
        public Builder options(GenerationOptions value) { options = Objects.requireNonNull(value); return this; }
        public Builder system(String text) { return message(new SystemMessage(text)); }
        public Builder user(String text) { return message(UserMessage.text(text)); }
        public Builder user(DataBlock... blocks) { return message(new UserMessage(List.of(blocks))); }
        public Builder assistant(String text) { return message(AssistantMessage.text(text)); }
        public Builder message(Message value) { messages.add(Objects.requireNonNull(value)); return this; }
        public Builder messages(Collection<? extends Message> values) { messages.addAll(values); return this; }
        public Builder tool(ToolDefinition value) { tools.add(Objects.requireNonNull(value)); return this; }
        public Builder tools(Collection<ToolDefinition> values) { tools.addAll(values); return this; }

        public ModelRequest build() {
            return new ModelRequest(Optional.ofNullable(model), messages, tools, options);
        }
    }

    @Override public String toString() {
        return "ModelRequest[messages=" + messages.size() + ", tools=" + tools.size() + "]";
    }
}
