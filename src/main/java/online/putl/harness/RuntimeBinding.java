package online.putl.harness;

import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Holds host capabilities outside the client request. No mutable conversation state. */
record RuntimeBinding(Workspace workspace, ContextAssembler assembler, AgentProfile profile,
                      Supplier<AgentRuntime.View> resources, ToolRegistry tools, ObservationRenderer renderer,
                      Consumer<TextEvidence> onRead, boolean liveView) implements TurnRuntime {
    RuntimeBinding {
        Objects.requireNonNull(profile);
        Objects.requireNonNull(resources);
        Objects.requireNonNull(tools);
        Objects.requireNonNull(onRead);
    }

    @Override
    public TurnRuntime forTurn() {
        if (!liveView) return this;
        var presented = resources.get();
        var guarded = tools.forTurn(presented.targets(), invocation -> {
            String name = invocation.call().name();
            var current = resources.get();
            return !current.disabledTools().contains(name)
                    && Objects.equals(invocation.target().orElse(null), current.targets().get(name));
        });
        return new RuntimeBinding(workspace, assembler, profile, () -> presented, guarded, renderer, onRead, false);
    }

    @Override
    public ModelRequest prepare(String task, int turn, int maxTurns, List<Observation> history, BooleanSupplier cancelled) {
        var view = workspace.view(profile.role());
        if (!history.isEmpty()) checkVersion(history.get(0).version());
        var current = resources.get();
        var visible = tools.visible(profile).stream().filter(t -> !current.disabledTools().contains(t.name())).toList();
        var inputs = new TurnInputs(current.environment(), visible, history, renderer);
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
    public void observed(Observation result) {
        result.evidence().forEach(onRead);
    }

    @Override
    public long commit(long version, Map<String, String> changes) {
        return workspace.commit(version, profile.role(), changes);
    }
}
