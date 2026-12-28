package online.putl.harness.runtime.tool;

/** Constraint within one decision. Cross-session consistency belongs to the backing service. */
public enum ExecutionMode {
    SINGLE, SERIAL, PARALLEL
}
