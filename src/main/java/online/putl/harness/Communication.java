package online.putl.harness;

import online.putl.harness.core.StreamDelta;
import online.putl.harness.runtime.tool.Tool;

/** Host channel bound to one conversation. Only an explicit tool policy can request approval. */
public interface Communication {
    Communication NONE = new Communication() {};

    default boolean cancelled() { return false; }
    default boolean approve(Tool.Invocation operation) { return false; }
    default void progress(Role actor, StreamDelta delta) {}
}
