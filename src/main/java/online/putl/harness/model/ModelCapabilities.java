package online.putl.harness.model;

/**
 * Features enabled for a concrete model route. A false flag includes unknown support.
 * Mixed text and tool calls are an available response shape, not a guarantee on every turn.
 */
public record ModelCapabilities(boolean streaming, boolean tools, boolean images, boolean textWithToolCall) {
    private static final ModelCapabilities UNKNOWN = new ModelCapabilities(false, false, false, false);

    public ModelCapabilities {
        if (textWithToolCall && !tools) throw new IllegalArgumentException("Mixed output needs tools");
    }

    public static ModelCapabilities unknown() { return UNKNOWN; }
}
