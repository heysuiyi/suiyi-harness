package online.putl.harness;

import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.Decision;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.resource.Citation;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.*;

import java.util.*;
import java.util.function.*;

/** The input and the tool dispatch share this decision's snapshot and host bindings. */
record WorkspaceTurn(ArtifactStore artifacts, ContextAssembler assembler, Role role,
                     Environment.Snapshot environment, Set<String> disabled, ToolRegistry tools,
                     ObservationRenderer renderer, Consumer<TextEvidence> onRead,
                     StageResources resources, ToolReview review) implements TurnRuntime {
    WorkspaceTurn(ArtifactStore artifacts, ContextAssembler assembler, Role role,
                  Environment.Snapshot environment, Set<String> disabled, ToolRegistry tools,
                  ObservationRenderer renderer, Consumer<TextEvidence> onRead, StageResources resources) {
        this(artifacts, assembler, role, environment, disabled, tools, renderer, onRead, resources, null);
    }

    WorkspaceTurn(ArtifactStore artifacts, ContextAssembler assembler, Role role,
                  Environment.Snapshot environment, Set<String> disabled, ToolRegistry tools,
                  ObservationRenderer renderer, Consumer<TextEvidence> onRead) {
        this(artifacts, assembler, role, environment, disabled, tools, renderer, onRead,
                new StageResources(null, role, List.of(), ignored -> {}));
    }

    @Override public ModelRequest prepare(String task, int turn, int maxTurns, List<Observation> history,
                                          BooleanSupplier cancelled) {
        return prepare(task, turn, maxTurns, history, cancelled, -1);
    }

    @Override public ExecutionMode mode(String name) { return tools.mode(name); }

    @Override public ModelRequest prepare(String task, int turn, int maxTurns, List<Observation> history,
                                          BooleanSupplier cancelled, int availableCalls) {
        var view = artifacts.view(role);
        if (!history.isEmpty()) checkVersion(history.get(0).version());
        var visible = tools.visible(role);
        if (!disabled.isEmpty()) visible = visible.stream().filter(t -> !disabled.contains(t.name())).toList();
        var hints = review == null ? "" : review.instructions(visible, tools, availableCalls);
        var inputs = new TurnInputs(environment, visible, history, renderer, hints);
        String limits = availableCalls < 0 ? "" : " maxCalls=" + availableCalls + " singleOnly="
                + visible.stream().map(Tool.Spec::name).filter(n -> mode(n) == ExecutionMode.SINGLE).toList();
        var request = inputs.assemble(assembler, view, role, task, turn, maxTurns, cancelled,
                resources.inputs(), resources::annotate, limits);
        return resources.select(request);
    }

    @Override public void checkVersion(long expected) { artifacts.checkVersion(expected); }

    @Override public void preflight(ModelRequest request, List<Decision.Use> calls, Map<String, Tool.Spec> visible,
                                    Batch batch) {
        if (review != null) review.check(this, request, calls, visible, batch);
    }

    @Override public Observation execute(ModelRequest request, Tool.Call call, Tool.Attempt attempt) {
        var dispatch = bind(request, call, attempt, request.cancelled());
        return dispatch.merge().apply(dispatch.work().get());
    }

    @Override public Dispatch bind(ModelRequest request, Tool.Call call, Tool.Attempt attempt, BooleanSupplier stop) {
        long version = request.context().version();
        checkVersion(version);
        // A grant added after preparation only becomes visible on the next decision.
        if (request.tools().stream().noneMatch(spec -> spec.name().equals(call.name()))) {
            return new Dispatch(() -> new Observation(request.turn(), version, call, Observation.Status.DENIED,
                    "Tool call denied"), UnaryOperator.identity(), false);
        }
        var binding = new ResourceAdapters.Binding(resources);
        var prepared = tools.prepare(role, request.turn(), version, call, stop, attempt,
                artifacts::checkVersion, binding::bind);
        return dispatch(call, binding, prepared);
    }

    Dispatch dispatch(Tool.Call call, ResourceAdapters.Binding binding, ToolRegistry.Prepared prepared) {
        if (prepared.authorized()) binding.ready();
        boolean parallel = prepared.authorized() && mode(call.name()) == ExecutionMode.PARALLEL;
        return new Dispatch(prepared.work(), binding::merge, parallel);
    }

    @Override public void observed(Observation result) {
        result.evidence().forEach(onRead);
        resources.observed(result);
    }

    @Override public Optional<Decision.Finish> resolveCitations(Decision.Finish finish) {
        return resources.resolveCitations(finish);
    }

    @Override public Optional<Citation> citation(String sourceId) { return resources.citation(sourceId); }

    @Override public long commit(long version, Map<String, String> changes) {
        return artifacts.commit(version, role, changes);
    }
}
