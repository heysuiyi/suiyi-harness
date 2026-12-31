package online.putl.harness;

import online.putl.harness.approval.PendingBatch;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.runtime.tool.Tool;

import java.util.Optional;

/** Host channel bound to one conversation. Only an explicit tool policy can request approval. */
public interface Communication {
    Communication NONE = new Communication() {};

    default boolean cancelled() { return false; }
    default boolean approve(Tool.Invocation operation) { return false; }
    /** Save one inactive host draft. Activate it only on a verified NEEDS_INPUT result. */
    default Optional<String> deferTools(PendingBatch batch) { return Optional.empty(); }
    default void progress(Role actor, StreamDelta delta) {}
}
