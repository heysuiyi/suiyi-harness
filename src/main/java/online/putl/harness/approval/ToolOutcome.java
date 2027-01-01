package online.putl.harness.approval;

import online.putl.harness.runtime.observation.Observation.Status;

import java.util.Objects;

/** A verified terminal result for one original PendingBatch position. Text must be safe to send. */
public record ToolOutcome(int index, Status status, String text) {
    public ToolOutcome {
        if (index < 0) throw new IllegalArgumentException("Negative tool position");
        Objects.requireNonNull(status);
        Objects.requireNonNull(text);
    }

    public static ToolOutcome success(int index, String text) { return new ToolOutcome(index, Status.SUCCESS, text); }
    public static ToolOutcome denied(int index, String text) { return new ToolOutcome(index, Status.DENIED, text); }

    @Override public String toString() { return "ToolOutcome[index=" + index + ", status=" + status + "]"; }
}
