package online.putl.harness.core.port;

import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Host-bound operations for one identity. Recheck access and versions before acting. */
public interface TurnRuntime {
    /** Bind request preparation and action dispatch to the same decision-local host state. */
    default TurnRuntime forTurn() { return this; }

    ModelRequest prepare(String task, int turn, int maxTurns, List<Observation> history, BooleanSupplier cancelled);

    void checkVersion(long expected);

    Observation execute(ModelRequest request, Tool.Call call);

    /**
     * Override to mark the actual handler boundary. An older runtime cannot prove that an
     * interrupted or failed dispatch had no effects, so assume work may start on entry.
     */
    default Observation execute(ModelRequest request, Tool.Call call, Tool.Attempt attempt) {
        attempt.markStarted();
        return execute(request, call);
    }

    /** Called after the completed exchange is in the run history, before another decision. */
    default void observed(Observation result) {}

    long commit(long version, Map<String, String> changes);
}
