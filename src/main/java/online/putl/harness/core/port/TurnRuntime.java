package online.putl.harness.core.port;

import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.Decision;
import online.putl.harness.resource.Citation;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ExecutionMode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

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
