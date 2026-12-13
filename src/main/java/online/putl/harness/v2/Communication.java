package online.putl.harness.v2;

import online.putl.harness.Role;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.runtime.tool.Tool;

/** Host channel bound to one conversation. Only an explicit tool policy can request approval. */
public interface Communication {
    default boolean cancelled() { return false; }
    default boolean approve(Tool.Invocation operation) { return false; }
    default void progress(Role actor, StreamDelta delta) {}
}
