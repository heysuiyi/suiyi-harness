package online.putl.harness.config;

/** Response to a FAILED tool observation. Ordinary denials and conflicts have their own outcomes. */
public enum ToolFailurePolicy {
    CONTINUE, STOP
}
