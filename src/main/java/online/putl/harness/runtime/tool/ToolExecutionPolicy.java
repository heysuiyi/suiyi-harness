package online.putl.harness.runtime.tool;

/**
 * A repeatable authorization check on a bound operation. Called before admission and again
 * before dispatch. Interactive approval belongs in the batch review pipeline.
 */
@FunctionalInterface
public interface ToolExecutionPolicy {
    boolean permits(Tool.Invocation operation);
}
