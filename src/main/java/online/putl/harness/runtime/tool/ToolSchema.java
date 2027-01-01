package online.putl.harness.runtime.tool;

import online.putl.harness.model.content.JsonObject;

import java.math.BigDecimal;
import java.util.*;

/** The portable schema subset accepted by local tools. Unsupported constraints fail at registration. */
final class ToolSchema {
    private ToolSchema() {}

    static JsonObject strings(Map<String, String> fields) {
        var properties = new TreeMap<String, Object>();
        fields.forEach((name, description) -> {
            Tool.validateName(name);
            properties.put(name, Map.of("type", "string", "description", description));
        });
        return JsonObject.of(Map.of("type", "object", "properties", properties,
                "required", List.copyOf(properties.keySet()), "additionalProperties", false));
    }

    static void validate(JsonObject schema) {
        if (!"object".equals(schema.get("type"))) throw new IllegalArgumentException("Expected object tool schema");
        validateNode(schema.values());
    }

    private static void validateNode(Object node) {
        if (!(node instanceof Map<?, ?> schema) || !(schema.get("type") instanceof String type)) {
            throw new IllegalArgumentException("Missing tool parameter type");
        }
        var keywords = new HashSet<>(List.of("type", "description", "enum", "title"));
        switch (type) {
            case "object" -> {
                keywords.addAll(List.of("properties", "required", "additionalProperties"));
                if (!(schema.get("properties") instanceof Map<?, ?> properties)
                        || schema.containsKey("additionalProperties") && !(schema.get("additionalProperties") instanceof Boolean)
                        || schema.containsKey("required") && (!(schema.get("required") instanceof List<?> required)
                        || !properties.keySet().containsAll(required))) {
                    throw new IllegalArgumentException("Invalid tool object schema");
                }
                properties.values().forEach(ToolSchema::validateNode);
            }
            case "array" -> {
                keywords.add("items");
                validateNode(schema.get("items"));
            }
            case "boolean", "integer", "number", "null", "string" -> { }
            default -> throw new IllegalArgumentException("Unsupported tool parameter type " + type);
        }
        if (!keywords.containsAll(schema.keySet()) || schema.containsKey("enum") && !(schema.get("enum") instanceof List<?>)) {
            throw new IllegalArgumentException("Unsupported tool constraint on " + type);
        }
    }

    static boolean accepts(JsonObject schema, JsonObject arguments) {
        return matches(schema.values(), arguments.values());
    }

    static boolean wellTyped(JsonObject schema, JsonObject arguments) {
        var properties = (Map<?, ?>) schema.get("properties");
        return arguments.values().entrySet().stream().allMatch(field ->
                !(properties.get(field.getKey()) instanceof Map<?, ?> child) || matches(child, field.getValue()));
    }

    /** Short text form for the host context budget. Providers receive the full definition. */
    static String describe(JsonObject schema) {
        var fields = new TreeMap<String, String>();
        for (var entry : ((Map<?, ?>) schema.get("properties")).entrySet()) {
            var field = (Map<?, ?>) entry.getValue();
            if (!"string".equals(field.get("type")) || !(field.get("description") instanceof String description)) {
                return schema.values().toString();
            }
            fields.put((String) entry.getKey(), description);
        }
        return fields.toString();
    }

    private static boolean matches(Map<?, ?> schema, Object value) {
        if (schema.get("enum") instanceof List<?> allowed && !allowed.contains(value)) return false;
        return switch ((String) schema.get("type")) {
            case "object" -> {
                if (!(value instanceof Map<?, ?> object)) yield false;
                if (schema.get("required") instanceof List<?> required && !object.keySet().containsAll(required)) yield false;
                var properties = (Map<?, ?>) schema.get("properties");
                yield object.entrySet().stream().allMatch(field ->
                        properties.get(field.getKey()) instanceof Map<?, ?> child
                                ? matches(child, field.getValue())
                                : !Boolean.FALSE.equals(schema.get("additionalProperties")));
            }
            case "array" -> value instanceof List<?> items
                    && items.stream().allMatch(item -> matches((Map<?, ?>) schema.get("items"), item));
            case "integer" -> value instanceof Number number && new BigDecimal(number.toString()).stripTrailingZeros().scale() <= 0;
            case "number" -> value instanceof Number;
            case "string" -> value instanceof String;
            case "boolean" -> value instanceof Boolean;
            case "null" -> value == null;
            default -> false;
        };
    }
}
