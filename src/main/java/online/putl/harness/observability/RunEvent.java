package online.putl.harness.observability;

import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;

import java.util.Optional;
import java.util.UUID;

/** Host-only diagnostics. Positions identify attempts without copying model-supplied identifiers. */
public sealed interface RunEvent {
    UUID runId();

    record Started(UUID runId) implements RunEvent {}

    /** RETURNED confirms a usable tool return, not that an external transaction committed. */
    enum ToolOutcome { NOT_STARTED, RETURNED, UNCERTAIN }

    /** Emitted once per dispatch. A cancelled or aborted dispatch may have no observation. */
    record ToolFinished(UUID runId, int turn, ToolOutcome outcome,
                        Optional<Observation.Status> observationStatus, long elapsedNanos, int index) implements RunEvent {
        public ToolFinished(UUID runId, int turn, ToolOutcome outcome,
                            Optional<Observation.Status> observationStatus, long elapsedNanos) {
            this(runId, turn, outcome, observationStatus, elapsedNanos, 0);
        }
    }

    record Finished(UUID runId, RunResult.Status status, int modelCalls, long elapsedNanos) implements RunEvent {}
}
