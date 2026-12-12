package online.putl.harness.core.port;

import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Host-bound operations for one identity. Recheck access and versions before acting. */
public interface TurnRuntime {
    ModelRequest prepare(String task, int turn, List<Observation> history, BooleanSupplier cancelled);

    Observation execute(ModelRequest request, Tool.Call call);

    long commit(long version, Map<String, String> changes);
}
