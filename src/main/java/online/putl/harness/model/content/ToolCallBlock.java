package online.putl.harness.model.content;

import java.util.Optional;

/** A model request, with either decoded arguments or a parse error. Capturing a request grants no authority. */
public record ToolCallBlock(String id, String name, Optional<JsonObject> parsedArguments,
                            Optional<String> argumentsError) implements AssistantBlock {
    public ToolCallBlock {
        if (id.isBlank() || name.isBlank()) throw new IllegalArgumentException("Missing tool call identity");
        if (parsedArguments.isPresent() == argumentsError.isPresent() || argumentsError.map(String::isBlank).orElse(false)) {
            throw new IllegalArgumentException("Provide either arguments or a parse error");
        }
    }

    public ToolCallBlock(String id, String name, JsonObject arguments) {
        this(id, name, Optional.of(arguments), Optional.empty());
    }

    public static ToolCallBlock invalid(String id, String name, String error) {
        return new ToolCallBlock(id, name, Optional.empty(), Optional.of(error));
    }

    public JsonObject arguments() {
        return parsedArguments.orElseThrow(() -> new IllegalStateException("Tool arguments could not be parsed"));
    }

    @Override public String toString() { return "ToolCallBlock[redacted]"; }
}
