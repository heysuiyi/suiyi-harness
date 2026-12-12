package online.putl.harness.runtime.observation;

import online.putl.harness.runtime.tool.Tool;

import java.util.Objects;
import java.util.TreeMap;

/** One tool exchange, associated with the workspace version used to request it. */
public record Observation(int turn, long version, Tool.Call call, Status status, String text) {
    public enum Status { SUCCESS, DENIED, INVALID_ARGUMENTS, FAILED }

    public Observation {
        if (turn < 1 || version < 0) throw new IllegalArgumentException("Invalid observation origin");
        Objects.requireNonNull(call);
        Objects.requireNonNull(status);
        Objects.requireNonNull(text);
    }

    public String describe() {
        return "turn=" + turn + " version=" + version + " call=" + call.id() + " tool=" + call.name()
                + " arguments=" + new TreeMap<>(call.arguments()) + " status=" + status + "\n" + text;
    }
}
