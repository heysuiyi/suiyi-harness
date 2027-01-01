package online.putl.harness.agent;

import online.putl.harness.client.TurnBudget;
import online.putl.harness.model.ModelRequest;
import online.putl.harness.model.message.AssistantMessage;

import java.util.Optional;

/**
 * Trusted, thread-safe request customizer. Runs before whole-request authorization and budgeting.
 * A follow-up is a new user message within the same turn budget. It never retries a failed response.
 */
public interface AgentInterceptor {
    default ModelRequest prepareRequest(ModelRequest request, TurnBudget budget) { return request; }

    default Optional<String> followUp(AssistantMessage answer) { return Optional.empty(); }
}
