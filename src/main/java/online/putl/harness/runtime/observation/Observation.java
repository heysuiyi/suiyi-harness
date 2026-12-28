package online.putl.harness.runtime.observation;

import online.putl.harness.runtime.tool.Tool;

import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

/** One tool exchange, associated with the workspace version used to request it. */
public record Observation(int turn, long version, Tool.Call call, Status status, String text,
                          List<TextEvidence> evidence) {
    public enum Status { SUCCESS, DENIED, INVALID_ARGUMENTS, FAILED, CONFLICT }

    /** Text and provenance travel together from the handler through projection. */
    public record Output(String text, List<TextEvidence> evidence) {
        public Output {
            Objects.requireNonNull(text);
            evidence = List.copyOf(evidence);
        }

        public Output(String text) {
            this(text, List.of());
        }
    }

    public Observation(int turn, long version, Tool.Call call, Status status, String text) {
        this(turn, version, call, status, text, List.of());
    }

    public Observation {
        if (turn < 1 || version < 0) throw new IllegalArgumentException("Invalid observation origin");
        Objects.requireNonNull(call);
        Objects.requireNonNull(status);
        Objects.requireNonNull(text);
        evidence = List.copyOf(evidence);
        if (status != Status.SUCCESS && !evidence.isEmpty()) throw new IllegalArgumentException("Failed read");
        for (var span : evidence) span.validate(text);
    }

    public String describe() {
        return "turn=" + turn + " version=" + version + " call=" + call.id() + " tool=" + call.name()
                + " arguments=" + new TreeMap<>(call.arguments()) + " status=" + status + "\n" + text;
    }
}
