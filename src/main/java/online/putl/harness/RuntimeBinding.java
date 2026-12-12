package online.putl.harness;

import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Holds host capabilities outside the client request. No mutable conversation state. */
record RuntimeBinding(Workspace workspace, ContextAssembler assembler, AgentProfile profile,
                      Environment environment, ToolRegistry tools, ObservationRenderer renderer) implements TurnRuntime {
    RuntimeBinding {
        Objects.requireNonNull(profile);
        Objects.requireNonNull(environment);
        Objects.requireNonNull(tools);
    }

    @Override
    public ModelRequest prepare(String task, int turn, int maxTurns, List<Observation> history, BooleanSupplier cancelled) {
        var view = workspace.view(profile.role());
        if (!history.isEmpty()) checkVersion(history.get(0).version());
        var projected = history.stream().map(o -> {
            var output = renderer.project(o, turn - o.turn());
            return new Observation(o.turn(), o.version(), o.call(), o.status(), output.text(), output.evidence());
        }).toList();
        var inputs = new TurnInputs(environment.inspect(), tools.visible(profile), projected);
        return inputs.assemble(assembler, view, profile.role(), task, turn, maxTurns, cancelled);
    }

    @Override
    public void checkVersion(long expected) {
        workspace.checkVersion(expected);
    }

    @Override
    public Observation execute(ModelRequest request, Tool.Call call) {
        return execute(request, call, new Tool.Attempt());
    }

    @Override
    public Observation execute(ModelRequest request, Tool.Call call, Tool.Attempt attempt) {
        long version = request.context().version();
        workspace.checkVersion(version);
        // A grant added after preparation only becomes visible on the next decision.
        if (request.tools().stream().noneMatch(spec -> spec.name().equals(call.name()))) {
            return new Observation(request.turn(), version, call, Observation.Status.DENIED, "Tool call denied");
        }
        return tools.invoke(profile, request.turn(), version, call, request.cancelled(), attempt, workspace::checkVersion);
    }

    @Override
    public long commit(long version, Map<String, String> changes) {
        return workspace.commit(version, profile.role(), changes);
    }
}
