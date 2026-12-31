package online.putl.harness.core.port;

import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.Decision;
import online.putl.harness.resource.Citation;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ExecutionMode;

import java.util.*;
import java.util.function.*;

/** Host-bound operations for one identity. Recheck access and versions before acting. */
public interface TurnRuntime {
    ModelRequest prepare(String task, int turn, int maxTurns, List<Observation> history, BooleanSupplier cancelled);

    default ModelRequest prepare(String task, int turn, int maxTurns, List<Observation> history,
                                 BooleanSupplier cancelled, int availableCalls) {
        return prepare(task, turn, maxTurns, history, cancelled);
    }

    default ExecutionMode mode(String visibleName) { return ExecutionMode.SINGLE; }

    void checkVersion(long expected);

    /** Mark the attempt immediately before handing control to the tool. */
    Observation execute(ModelRequest request, Tool.Call call, Tool.Attempt attempt);

    /** Bind on the loop thread. Only work may run elsewhere. Merge once, in decision order. */
    record Dispatch(Supplier<Observation> work, UnaryOperator<Observation> merge, boolean parallel) {}

    /** Positions are relative to the original decision. Only a late binder can start a handler. */
    interface Batch {
        BooleanSupplier cancelled();
        boolean stopOnFailure();
        void allow(int index, Function<Tool.Attempt, Dispatch> binder);
        void reject(int index, Observation observation, Exception failure);
        void rejectBatch();
        void defer(Optional<String> reference);
    }

    /**
     * Called once after structural checks and reservation. Leave the plan untouched for ordinary binding.
     * Otherwise supply exactly one late binder or rejection per position, or stop the entire batch.
     * The plan belongs to the control thread and may only be populated during this callback.
     */
    default void preflight(ModelRequest request, List<Decision.Use> calls, Map<String, Tool.Spec> visible, Batch batch) {}

    default Dispatch bind(ModelRequest request, Tool.Call call, Tool.Attempt attempt, BooleanSupplier stop) {
        return new Dispatch(() -> execute(request, call, attempt), UnaryOperator.identity(), false);
    }

    /** Called after the completed exchange is in the run history, before another decision. */
    default void observed(Observation result) {}

    /** Resolve against this decision's selected inputs only. Unknown tokens fail closed. */
    default Optional<Citation> citation(String sourceId) { return Optional.empty(); }

    default Optional<Decision.Finish> resolveCitations(Decision.Finish finish) {
        return finish.resolveCitations(this::citation);
    }

    long commit(long version, Map<String, String> changes);
}
