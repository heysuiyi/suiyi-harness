package online.putl.harness;

import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.agent.AgentInterceptor;
import online.putl.harness.approval.*;
import online.putl.harness.client.*;
import online.putl.harness.config.*;
import online.putl.harness.core.*;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.model.ModelClient;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.resource.WorkspaceHandle;
import online.putl.harness.runtime.tool.*;

import java.util.*;
import java.util.function.*;

/** Application configuration. Build once and inject the resulting Harness into services. */
public final class HarnessBuilder {
    private final Map<String, Tool<?>> tools = new LinkedHashMap<>();
    private final Map<String, ReviewSpec<?>> reviews = new HashMap<>();
    private final List<ApprovalRegistry.Registration> approvals = new ArrayList<>();
    private final List<String> defaults = new ArrayList<>();
    private final List<ToolExecutionPolicy> policies = new ArrayList<>();
    private final List<AgentInterceptor> interceptors = new ArrayList<>();
    private ModelClient model;
    private DecisionSource decisions;
    private Workspace workspace = context -> {};
    private AgentPlan plan;
    private AgentPlan agentPlan;
    private HarnessOptions application = HarnessOptions.builder().build();
    private final HarnessOptions.Builder instance = HarnessOptions.builder();
    private UnaryOperator<AgentLoop> requestBudget = UnaryOperator.identity();
    private UnaryOperator<AgentLoop> repetitions = UnaryOperator.identity();
    private Consumer<? super RunEvent> observer;

    /** Merge application settings. Explicit per-instance setters always take precedence. */
    public HarnessBuilder options(HarnessOptions layer) { application = application.withOverrides(layer); return this; }

    public HarnessBuilder toolPolicy(ToolExecutionPolicy policy) {
        policies.add(Objects.requireNonNull(policy));
        return this;
    }

    public HarnessBuilder interceptor(AgentInterceptor interceptor) {
        interceptors.add(Objects.requireNonNull(interceptor));
        return this;
    }

    public HarnessBuilder model(ModelClient client) { model = Objects.requireNonNull(client); return this; }
    public HarnessBuilder decisions(DecisionSource source) { decisions = Objects.requireNonNull(source); return this; }
    public HarnessBuilder workspace(Workspace value) { workspace = Objects.requireNonNull(value); return this; }
    public HarnessBuilder plan(AgentPlan value) { plan = Objects.requireNonNull(value); return this; }
    public HarnessBuilder tools(Tool<?>... operations) {
        for (var operation : operations) tool(operation);
        return this;
    }

    public HarnessBuilder tool(Tool<?> tool) { ToolRegistry.register(tools, tool); return this; }
    public HarnessBuilder tool(Tool<?> tool, ExecutionMode mode) { return tool(tool.withMode(mode)); }

    public <T> HarnessBuilder tool(Tool<T> tool, ExecutionMode mode, ReviewSpec<? super T> review) {
        Objects.requireNonNull(review);
        tool(tool, mode);
        reviews.put(tool.spec().name(), review);
        return this;
    }

    public HarnessBuilder standardApprovals() {
        return approvalMode("manual", "由我确认", "写入前核对差异", Approval.manual())
                .approvalMode("full-access", "完全访问", "在已授予范围内直接执行", Approval.fullAccess())
                .defaultApproval("manual");
    }

    public HarnessBuilder approvalMode(String id, String name, String description, Approval implementation) {
        approvals.add(new ApprovalRegistry.Registration(id, name, description, implementation));
        return this;
    }

    public HarnessBuilder defaultApproval(String id) { defaults.add(id); return this; }

    /** One stage with this session's registered tools, subject to the usual per-turn restrictions. */
    public HarnessBuilder agent(AgentDefinition definition) {
        return agent(definition, (request, finish) -> true);
    }

    public HarnessBuilder agent(AgentDefinition definition, BiPredicate<TurnRequest, Decision.Finish> acceptance) {
        agentPlan = AgentPlan.single(definition.name(), definition.prompt(), Objects.requireNonNull(acceptance));
        return this;
    }

    /** Only independent, explicitly parallel calls can overlap. */
    public HarnessBuilder maxConcurrency(int n) { instance.tools(t -> t.maxConcurrency(n)); return this; }
    public HarnessBuilder maxCallsPerTurn(int n) { instance.tools(t -> t.maxCallsPerTurn(n)); return this; }
    public HarnessBuilder maxToolCalls(int n) { instance.tools(t -> t.maxToolCalls(n)); return this; }

    /** Shared by all stages of a single run. */
    public HarnessBuilder maxTurns(int n) { instance.runtime(r -> r.maxTurns(n)); return this; }

    /** Conflicts eligible for another model decision. There are no automatic retries. */
    public HarnessBuilder maxConflictReplans(int n) { instance.runtime(r -> r.maxConflictReplans(n)); return this; }

    /** Sum of block text lengths in UTF-16 units. */
    public HarnessBuilder contextBudget(int n) { instance.context(c -> c.maxContextUnits(n)); return this; }

    /**
     * After selection and authorization, estimate the full outbound input, including any
     * host templates, history and protocol encoding. Use the same units for the window,
     * input estimate and output reservation. This check never truncates selected content.
     */
    public HarnessBuilder requestBudget(long window, long reservedOutput, ToLongFunction<TurnRequest> estimate) {
        Objects.requireNonNull(estimate);
        return requestBudgetForTurn(window, reservedOutput, (request, budget) -> estimate.applyAsLong(request));
    }

    /** Replaces any earlier request window, including one installed by requestBudget. */
    public HarnessBuilder requestBudgetForTurn(long window, long reservedOutput,
                                        ToLongBiFunction<TurnRequest, TurnBudget> estimate) {
        if (window <= 0) throw new IllegalArgumentException("requestBudget.window must be positive");
        if (reservedOutput < 0 || reservedOutput > window) {
            throw new IllegalArgumentException("requestBudget.reservedOutput must be between zero and window");
        }
        Objects.requireNonNull(estimate);
        requestBudget = loop -> loop.withRequestBudgetForTurn(window, reservedOutput, estimate);
        return this;
    }

    /** Restrict this policy to deterministic reads. Compares private inputs by value as well. */
    public HarnessBuilder stopOnRepetition(int sameResults, Set<String> names) {
        if (sameResults < 2) throw new IllegalArgumentException("Need at least two results to compare");
        var selected = Set.copyOf(names);
        repetitions = loop -> loop.stoppingOnRepetition(sameResults, selected);
        return this;
    }

    /** Stop after a FAILED exchange. Denials and invalid arguments remain recoverable. */
    public HarnessBuilder stopOnToolFailure() { return failurePolicy(ToolFailurePolicy.STOP); }
    public HarnessBuilder failurePolicy(ToolFailurePolicy p) { instance.tools(t -> t.failurePolicy(p)); return this; }
    public HarnessBuilder traceLevel(TraceLevel level) { instance.observation(o -> o.traceLevel(level)); return this; }

    /** Diagnostic events contain no host DTOs, tool arguments or exception details. */
    public HarnessBuilder observe(Consumer<? super RunEvent> listener) {
        observer = Objects.requireNonNull(listener);
        return this;
    }

    private AgentRuntime.LoopFactory loopFactory(ResolvedHarnessOptions options) {
        // Snapshot the builder once. Later overrides cannot change an existing harness.
        var client = model;
        var chain = List.copyOf(interceptors);
        var source = decisions;
        Function<Supplier<? extends TurnRuntime>, AgentLoop> create = client == null
                ? turns -> new AgentLoop(turns, source) : turns -> new AgentLoop(turns, client, chain);
        var setup = create.andThen(requestBudget).andThen(repetitions);
        if (options.tools().failurePolicy() == ToolFailurePolicy.STOP) {
            setup = setup.andThen(AgentLoop::stoppingOnToolFailure);
        }
        var listener = observer;
        if (listener == null) return setup::apply;
        boolean includeTools = options.observation().traceLevel() == TraceLevel.TOOLS;
        var withEvents = setup.andThen(loop -> loop.observing(event -> {
            if (includeTools || !(event instanceof RunEvent.ToolFinished)) listener.accept(event);
        }));
        return withEvents::apply;
    }

    public Harness build() {
        if ((this.model == null) == (this.decisions == null)) {
            throw new IllegalStateException("Choose exactly one model or decision source");
        }
        if (model == null && !interceptors.isEmpty()) throw new IllegalStateException("Interceptors require a model");
        boolean agent = this.agentPlan != null;
        if (agent && this.plan != null) throw new IllegalStateException("Choose either agent or plan");
        var skills = List.copyOf(workspace.skills());
        if (!skills.isEmpty() && !agent) throw new IllegalStateException("Workspace skills require an agent");
        // A custom Workspace can supply definitions without using Workspace.Builder.
        var names = new HashSet<String>();
        for (var skill : skills) {
            if (!names.add(skill.name())) throw new IllegalStateException("Duplicate skill: " + skill.name());
        }
        var collected = new LinkedHashMap<>(this.tools);
        workspace.tools().forEach(tool -> ToolRegistry.register(collected, tool));
        var tools = Map.copyOf(collected);
        var approvals = new ApprovalRegistry(this.approvals, this.defaults);
        var specs = new HashMap<>(this.reviews);
        var workspaceSpecs = workspace.reviewSpecs();
        for (var entry : workspaceSpecs.entrySet()) {
            if (!tools.containsKey(entry.getKey()) || this.tools.containsKey(entry.getKey())) {
                throw new IllegalStateException("Review requires a matching workspace tool");
            }
            specs.put(entry.getKey(), entry.getValue());
        }
        var reviews = Map.copyOf(specs);
        approvals.validate(tools.keySet(), reviews);
        var options = this.application.withOverrides(this.instance.build()).resolve();
        var calls = options.tools();
        var limits = new ToolRun.Limits(calls.maxCallsPerTurn(), calls.maxToolCalls(),
                options.runtime().maxConflictReplans(), calls.maxConcurrency());
        var plan = agent ? this.agentPlan : Objects.requireNonNullElseGet(this.plan, AgentPlan::single);
        var runtime = new DefaultAgentRuntime(this.loopFactory(options), plan, options.runtime().maxTurns(), limits,
                options.context().maxContextUnits(), this.plan == null, model != null);
        return new DefaultHarness(workspace, agent, skills, tools, approvals, reviews, runtime, options, List.copyOf(policies));
    }

}
