package online.putl.harness.model.message;

/** Terminal reason for one generation. Only TOOL_USE may request execution. */
public enum StopReason { STOP, LENGTH, TOOL_USE, ERROR, ABORTED }
