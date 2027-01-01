package online.putl.harness.model;

import online.putl.harness.model.message.AssistantMessage;

/**
 * Implement one provider exchange. Deliver optional progress before returning the complete message.
 * Implementations own transport, provider-specific encoding, capability checks and resource cleanup.
 */
@FunctionalInterface
public interface ModelAdapter {
    /** Capabilities guaranteed by the adapter when no explicit model is selected. */
    default ModelCapabilities capabilities() { return ModelCapabilities.unknown(); }

    /** Routers must resolve this using the same route as generate(). */
    default ModelCapabilities capabilities(ModelRef model) { return capabilities(); }

    AssistantMessage generate(ModelRequest request, ModelOutput output) throws Exception;
}
