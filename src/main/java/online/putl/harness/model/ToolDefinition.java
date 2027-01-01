package online.putl.harness.model;

import online.putl.harness.model.content.JsonObject;

import java.util.Map;
import java.util.Objects;

/** Model-visible tool declaration with a JSON Schema for its arguments. */
public record ToolDefinition(String name, String description, JsonObject parameters) {
    public ToolDefinition {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Missing tool name");
        if (description == null || description.isBlank()) throw new IllegalArgumentException("Missing tool description");
        Objects.requireNonNull(parameters);
    }

    public static ToolDefinition of(String name, String description, Map<String, ?> parameters) {
        return new ToolDefinition(name, description, JsonObject.of(parameters));
    }

    @Override public String toString() { return "ToolDefinition[" + name + "]"; }
}
