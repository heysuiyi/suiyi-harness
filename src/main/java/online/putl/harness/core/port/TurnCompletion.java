package online.putl.harness.core.port;

import online.putl.harness.client.TurnRequest;
import online.putl.harness.model.ToolDefinition;
import online.putl.harness.model.content.JsonObject;

import java.util.Optional;

/** A per-stage optional completion declaration. It cannot dispatch work or grant tool access. */
public interface TurnCompletion {
    TurnCompletion NONE = new TurnCompletion() {};

    default boolean reserved(String name) { return false; }
    default Optional<ToolDefinition> declaration(TurnRequest request) { return Optional.empty(); }
    default void propose(JsonObject arguments) {}
    default void discard() {}
}
