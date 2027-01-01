package online.putl.harness.core;

import online.putl.harness.observability.InputTrace;
import online.putl.harness.model.message.Message;
import online.putl.harness.resource.Citation;
import online.putl.harness.runtime.observation.Observation;

import java.util.*;

/** Host-only result. Observations may contain private data and must not be shared implicitly. */
public record RunResult(Status status, String message, OptionalLong committedVersion,
                        List<InputTrace> trace, List<Observation> observations, Details details, List<Message> messages) {
    public enum Status {
        COMPLETED, NEEDS_INPUT, TURN_LIMIT, CANCELLED, CONFLICT, CONTEXT_LIMIT, DENIED, DUPLICATE_CALL, REJECTED,
        MODEL_FAILED, RUNTIME_FAILED, NO_PROGRESS, TOOL_LIMIT, TRUNCATED
    }

    public RunResult {
        trace = List.copyOf(trace);
        observations = List.copyOf(observations);
        messages = List.copyOf(messages);
        Objects.requireNonNull(details);
    }

    @Override public String toString() {
        return "RunResult[status=" + status + ", turns=" + trace.size() + ", observations=" + observations.size() + "]";
    }

    RunResult(Status status, String message, OptionalLong committedVersion,
              List<InputTrace> trace, List<Observation> observations, Details details) {
        this(status, message, committedVersion, trace, observations, details, List.of());
    }

    RunResult withMessages(List<Message> messages) {
        return new RunResult(status, message, committedVersion, trace, observations, details, messages);
    }

    public RunResult(Status status, String message, OptionalLong committedVersion,
                     List<InputTrace> trace, List<Observation> observations) {
        this(status, message, committedVersion, trace, observations, Details.EMPTY);
    }

    /** The host can inspect the cause. Output receiver exceptions never leave the delivery channel. */
    public record Failure(Source source, Optional<Exception> cause) {
        public enum Source { MODEL, TOOL_AUTHORIZATION, TOOL_EXECUTION, OUTPUT, RUNTIME }

        @Override public String toString() { return source.name(); }
    }

    /** Private data is deliberately excluded from record rendering and observation history. */
    public static final class Details {
        static final Details EMPTY = new Details(null, null, List.of(), null, List.of());
        private final Object value;
        private final String reference;
        private final List<Object> metadata;
        private final Failure failure;
        private final List<Citation> citations;

        Details(Object value, String reference, List<Object> metadata, Failure failure, List<Citation> citations) {
            this.value = value;
            this.reference = reference;
            this.metadata = List.copyOf(metadata);
            this.failure = failure;
            this.citations = List.copyOf(citations);
        }

        @Override public String toString() { return "[redacted]"; }
    }

    public <T> Optional<T> value(Class<T> type) {
        return status == Status.COMPLETED
                ? Optional.ofNullable(details.value).filter(type::isInstance).map(type::cast)
                : Optional.empty();
    }

    /** A receipt may survive late cancellation. Check status before offering to resume. */
    public Optional<String> pauseReference() { return Optional.ofNullable(details.reference); }

    public Optional<Failure> failure() { return Optional.ofNullable(details.failure); }

    /** Recheck current user access when following these locations. */
    public List<Citation> citations() { return status == Status.COMPLETED ? details.citations : List.of(); }

    public <T> List<T> metadata(Class<T> type) {
        return details.metadata.stream().filter(type::isInstance).map(type::cast).toList();
    }

    /** Carry only explicitly attached call metadata across a stage boundary. */
    public RunResult withEarlierMetadata(List<?> earlier) {
        if (earlier.isEmpty()) return this;
        var all = new ArrayList<Object>(earlier);
        all.addAll(details.metadata);
        return new RunResult(status, message, committedVersion, trace, observations,
                new Details(details.value, details.reference, all, details.failure, details.citations), messages);
    }
}
