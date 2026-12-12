package online.putl.harness.core;

import online.putl.harness.observability.InputTrace;
import online.putl.harness.runtime.observation.Observation;

import java.util.List;
import java.util.OptionalLong;

/** Host-only result. Observations may contain private data and must not be shared implicitly. */
public record RunResult(Status status, String message, OptionalLong committedVersion,
                        List<InputTrace> trace, List<Observation> observations) {
    public enum Status {
        COMPLETED, NEEDS_INPUT, TURN_LIMIT, CANCELLED, CONFLICT, CONTEXT_LIMIT, DENIED, DUPLICATE_CALL, REJECTED,
        MODEL_FAILED, RUNTIME_FAILED, NO_PROGRESS
    }

    public RunResult {
        trace = List.copyOf(trace);
        observations = List.copyOf(observations);
    }
}
