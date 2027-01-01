package online.putl.harness;

import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.agent.Skill;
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

/** Reusable host configuration. No user, current directory or session state is bound here. */
public final class Harness {
    private final Workspace workspace;
    private final boolean agent;
    private final List<Skill> skills;
    private final Map<String, Tool<?>> tools;
    private final ApprovalRegistry approvals;
    private final Map<String, ReviewSpec<?>> reviews;
    private final HarnessRuntime.Runner runtime;
    private final ResolvedHarnessOptions options;

    private Harness(Builder builder) {
        if ((builder.model == null) == (builder.decisions == null)) {
            throw new IllegalStateException("Choose exactly one model or decision source");
        }
        workspace = builder.workspace;
        agent = builder.agentPlan != null;
        if (agent && builder.plan != null) throw new IllegalStateException("Choose either agent or runtime");
        skills = List.copyOf(workspace.skills());
        if (!skills.isEmpty() && !agent) throw new IllegalStateException("Workspace skills require an agent");
        // A custom Workspace can supply definitions without using Workspace.Builder.
        var names = new HashSet<String>();
        for (var skill : skills) {
            if (!names.add(skill.name())) throw new IllegalStateException("Duplicate skill: " + skill.name());
        }
        var collected = new LinkedHashMap<>(builder.tools);
        workspace.tools().forEach(tool -> ToolRegistry.register(collected, tool));
        tools = Map.copyOf(collected);
        approvals = new ApprovalRegistry(builder.approvals, builder.defaults);
        var specs = new HashMap<>(builder.reviews);
        var workspaceSpecs = workspace.reviewSpecs();
        for (var entry : workspaceSpecs.entrySet()) {
            if (!tools.containsKey(entry.getKey()) || builder.tools.containsKey(entry.getKey())) {
                throw new IllegalStateException("Review requires a matching workspace tool");
            }
            specs.put(entry.getKey(), entry.getValue());
        }
        reviews = Map.copyOf(specs);
        approvals.validate(tools.keySet(), reviews);
        options = builder.application.withOverrides(builder.instance.build()).resolve();
        var calls = options.tools();
        var limits = new ToolRun.Limits(calls.maxCallsPerTurn(), calls.maxToolCalls(),
                options.runtime().maxConflictReplans(), calls.maxConcurrency());
        var plan = agent ? builder.agentPlan : Objects.requireNonNullElseGet(builder.plan, HarnessRuntime::single);
        runtime = new HarnessRuntime.Runner(builder.loopFactory(options), plan, options.runtime().maxTurns(), limits,
                options.context().maxContextUnits(), builder.plan == null);
    }

    public static Builder builder() { return new Builder(); }

    /** Immutable settings, independent of each run's remaining allowance. */
    public ResolvedHarnessOptions resolvedOptions() { return options; }

    /** The application filters this catalog and verifies the user's choice on every submission. */
    public List<ApprovalDescriptor> approvalModes() { return approvals.descriptors; }
    public Optional<String> defaultApprovalId() { return approvals.defaultId(); }

    public Conversation conversation(Object... inputs) {
        return conversation(ConversationStore.memory(), inputs);
    }

    public Conversation conversation(ConversationStore store, Object... inputs) {
        if (!workspace.providers().isEmpty()) throw new IllegalStateException("Use openWorkspace with a verified scope");
        return bind(null, () -> {}, store, inputs);
    }

    /** The host must verify membership and supply its own trusted scope before opening. */
    public WorkspaceHandle openWorkspace(String workspaceId, Object verifiedScope) {
        return new OpenWorkspace(this, workspaceId, verifiedScope, workspace.providers());
    }

    Conversation bind(ResourceDirectory directory, Runnable release, ConversationStore store, Object[] inputs) {
        var context = new WorkspaceContext(List.of(inputs), tools, reviews, directory);
        return OwnedResources.open(() -> {
            workspace.prepare(context);
            var state = agent ? new SessionSkills() : null;
            if (!skills.isEmpty()) {
                context.resource(SessionSkills.class, state);
                context.contribute(state::contribute);
            }
            context.initialize(options.context().maxContextUnits(), approvals);
            if (!skills.isEmpty()) state.resolve(skills, context.toolNames());
            return new Conversation(context, runtime, release, state, approvals, store);
        }, context::close);
    }

    /** A one-shot run never retains the temporary workspace. */
    public RunCall run(String text, Object... inputs) { return run(new TaskRequest(text), inputs); }

    public RunCall run(TaskRequest task, Object... inputs) {
        Objects.requireNonNull(task);
        var bindings = inputs.clone();
        return new RunCall(call -> {
            try (var conversation = conversation(bindings)) {
                return conversation.submit(task, call);
            }
        });
    }

    public static final class Builder {
        private final Map<String, Tool<?>> tools = new LinkedHashMap<>();
        private final Map<String, ReviewSpec<?>> reviews = new HashMap<>();
        private final List<ApprovalRegistry.Registration> approvals = new ArrayList<>();
        private final List<String> defaults = new ArrayList<>();
        private ModelClient model;
        private DecisionSource decisions;
        private Workspace workspace = context -> {};
        private HarnessRuntime.Plan plan;
        private HarnessRuntime.Plan agentPlan;
        private HarnessOptions application = HarnessOptions.builder().build();
        private final HarnessOptions.Builder instance = HarnessOptions.builder();
        private UnaryOperator<AgentLoop> requestBudget = UnaryOperator.identity();
        private UnaryOperator<AgentLoop> repetitions = UnaryOperator.identity();
        private Consumer<? super RunEvent> observer;

        /** Merge application settings. Explicit per-instance setters always take precedence. */
        public Builder options(HarnessOptions layer) { application = application.withOverrides(layer); return this; }

        public Builder model(ModelClient client) { model = Objects.requireNonNull(client); return this; }
        public Builder decisions(DecisionSource source) { decisions = Objects.requireNonNull(source); return this; }
        public Builder workspace(Workspace value) { workspace = Objects.requireNonNull(value); return this; }
        public Builder runtime(HarnessRuntime.Plan value) { plan = Objects.requireNonNull(value); return this; }
        public Builder tool(Tool<?> tool) { ToolRegistry.register(tools, tool); return this; }
        public Builder tool(Tool<?> tool, ExecutionMode mode) { return tool(tool.withMode(mode)); }

        public <T> Builder tool(Tool<T> tool, ExecutionMode mode, ReviewSpec<? super T> review) {
            Objects.requireNonNull(review);
            tool(tool, mode);
            reviews.put(tool.spec().name(), review);
            return this;
        }

        public Builder standardApprovals() {
            return approvalMode("manual", "由我确认", "写入前核对差异", Approval.manual())
                    .approvalMode("full-access", "完全访问", "在已授予范围内直接执行", Approval.fullAccess())
                    .defaultApproval("manual");
        }

        public Builder approvalMode(String id, String name, String description, Approval implementation) {
            approvals.add(new ApprovalRegistry.Registration(id, name, description, implementation));
            return this;
        }

        public Builder defaultApproval(String id) { defaults.add(id); return this; }

        /** One stage with this session's registered tools, subject to the usual per-turn restrictions. */
        public Builder agent(AgentDefinition definition) {
            return agent(definition, (request, finish) -> true);
        }

        public Builder agent(AgentDefinition definition, BiPredicate<TurnRequest, Decision.Finish> acceptance) {
            agentPlan = HarnessRuntime.single(definition.name(), definition.prompt(), Objects.requireNonNull(acceptance));
            return this;
        }

        /** Only independent, explicitly parallel calls can overlap. */
        public Builder maxConcurrency(int n) { instance.tools(t -> t.maxConcurrency(n)); return this; }
        public Builder maxCallsPerTurn(int n) { instance.tools(t -> t.maxCallsPerTurn(n)); return this; }
        public Builder maxToolCalls(int n) { instance.tools(t -> t.maxToolCalls(n)); return this; }

        /** Shared by all stages of a single run. */
        public Builder maxTurns(int n) { instance.runtime(r -> r.maxTurns(n)); return this; }

        /** Conflicts eligible for another model decision. There are no automatic retries. */
        public Builder maxConflictReplans(int n) { instance.runtime(r -> r.maxConflictReplans(n)); return this; }

        /** Sum of block text lengths in UTF-16 units. */
        public Builder contextBudget(int n) { instance.context(c -> c.maxContextUnits(n)); return this; }

        /**
         * After selection and authorization, estimate the full outbound input, including any
         * host templates, history and protocol encoding. Use the same units for the window,
         * input estimate and output reservation. This check never truncates selected content.
         */
        public Builder requestBudget(long window, long reservedOutput, ToLongFunction<TurnRequest> estimate) {
            Objects.requireNonNull(estimate);
            return requestBudgetForTurn(window, reservedOutput, (request, budget) -> estimate.applyAsLong(request));
        }

        /** Replaces any earlier request window, including one installed by requestBudget. */
        public Builder requestBudgetForTurn(long window, long reservedOutput,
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
        public Builder stopOnRepetition(int sameResults, Set<String> names) {
            if (sameResults < 2) throw new IllegalArgumentException("Need at least two results to compare");
            var selected = Set.copyOf(names);
            repetitions = loop -> loop.stoppingOnRepetition(sameResults, selected);
            return this;
        }

        /** Stop after a FAILED exchange. Denials and invalid arguments remain recoverable. */
        public Builder stopOnToolFailure() { return failurePolicy(ToolFailurePolicy.STOP); }
        public Builder failurePolicy(ToolFailurePolicy p) { instance.tools(t -> t.failurePolicy(p)); return this; }
        public Builder traceLevel(TraceLevel level) { instance.observation(o -> o.traceLevel(level)); return this; }

        /** Diagnostic events contain no host DTOs, tool arguments or exception details. */
        public Builder observe(Consumer<? super RunEvent> listener) {
            observer = Objects.requireNonNull(listener);
            return this;
        }

        private Function<Supplier<? extends TurnRuntime>, AgentLoop> loopFactory(ResolvedHarnessOptions options) {
            // Snapshot the builder once. Later overrides cannot change an existing harness.
            var client = model;
            var source = decisions;
            Function<Supplier<? extends TurnRuntime>, AgentLoop> create = client == null
                    ? turns -> new AgentLoop(turns, source) : turns -> new AgentLoop(turns, client);
            var setup = create.andThen(requestBudget).andThen(repetitions);
            if (options.tools().failurePolicy() == ToolFailurePolicy.STOP) {
                setup = setup.andThen(AgentLoop::stoppingOnToolFailure);
            }
            var listener = observer;
            if (listener == null) return setup;
            boolean includeTools = options.observation().traceLevel() == TraceLevel.TOOLS;
            return setup.andThen(loop -> loop.observing(event -> {
                if (includeTools || !(event instanceof RunEvent.ToolFinished)) listener.accept(event);
            }));
        }

        public Harness build() { return new Harness(this); }
    }
}
