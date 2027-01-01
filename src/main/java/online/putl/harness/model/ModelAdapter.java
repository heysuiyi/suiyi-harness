package online.putl.harness.model;

import online.putl.harness.model.message.AssistantMessage;

/**
 * Implement one provider exchange. Deliver optional progress before returning the complete message.
 * Implementations own transport, provider-specific encoding, capability checks and resource cleanup.
 */
@FunctionalInterface
public interface ModelAdapter {
    AssistantMessage generate(ModelRequest request, ModelOutput output) throws Exception;
}
