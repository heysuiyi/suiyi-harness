package online.putl.harness;

import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.agent.Skill;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.TurnBudget;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.config.ResolvedHarnessOptions;
import online.putl.harness.config.ToolFailurePolicy;
import online.putl.harness.config.TraceLevel;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.core.RunResult;
import online.putl.harness.core.ToolRun;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.resource.WorkspaceHandle;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.ToLongBiFunction;
import java.util.function.ToLongFunction;
import java.util.function.UnaryOperator;

/** Reusable host configuration. No user, current directory or session state is bound here. */
public final class Harness {
    private final Workspace workspace;
    private final boolean agent;
    private final List<Skill> skills;
    private final Map<String, Tool> tools;
    private final HarnessRuntime runtime;
    private final ResolvedHarnessOptions options;

    private Harness(Builder builder) {
        if (builder.model == null) throw new IllegalStateException("Missing model");
        workspace = builder.workspace;
        agent = builder.agentPlan != null;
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
        options = builder.application.withOverrides(builder.instance.build()).resolve();
        var calls = options.tools();
        var limits = new ToolRun.Limits(calls.maxCallsPerTurn(), calls.maxToolCalls(),
                options.runtime().maxConflictReplans(), calls.maxConcurrency());
        runtime = new HarnessRuntime(builder.model, builder.executionPlan(), options.runtime().maxTurns(), limits,
                builder.loopSettings(options));
    }

    public static Builder builder() { return new Builder(); }

    /** Immutable settings, independent of each run's remaining allowance. */
    public ResolvedHarnessOptions resolvedOptions() { return options; }

    public Session open(Object... inputs) {
        if (!workspace.providers().isEmpty()) throw new IllegalStateException("Use openWorkspace with a verified scope");
        return openSession(null, () -> {}, inputs);
    }

    /** The host must verify membership and supply its own trusted scope before opening. */
    public WorkspaceHandle openWorkspace(String workspaceId, Object verifiedScope) {
        return new OpenWorkspace(this, workspaceId, verifiedScope, workspace.providers());
    }

    Session openSession(ResourceDirectory directory, Runnable release, Object[] inputs) {
        var context = new WorkspaceContext(List.of(inputs), tools, directory);
        try {
            workspace.prepare(context);
            var state = agent ? new SessionSkills() : null;
            if (!skills.isEmpty()) {
                context.resource(SessionSkills.class, state);
                context.contribute(state::contribute);
            }
            context.initialize(options.context().maxContextUnits());
            if (!skills.isEmpty()) state.resolve(skills, context.toolNames());
            return new Session(context, runtime, release, state);
        } catch (RuntimeException | Error failure) {
            try {
                context.close();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** A one-shot run never retains the temporary workspace. */
    public RunResult run(String task) {
        try (var session = open()) {
            return session.run(task);
        }
    }

    public static final class Builder {
        private final Map<String, Tool> tools = new LinkedHashMap<>();
        private ModelClient model;
        private Workspace workspace = context -> {};
        private HarnessRuntime.Plan plan;
        private HarnessRuntime.Plan agentPlan;
        private HarnessOptions application = HarnessOptions.builder().build();
        private final HarnessOptions.Builder instance = HarnessOptions.builder();
        private UnaryOperator<AgentLoop> requestBudget = UnaryOperator.identity();
        private UnaryOperator<AgentLoop> repetitions = UnaryOperator.identity();
        private Consumer<? super RunEvent> observer;

        /** Merge application settings. Explicit per-instance setters always take precedence. */
        public Builder options(HarnessOptions options) {
            application = application.withOverrides(options);
            return this;
        }

        public Builder model(ModelClient model) {
            this.model = Objects.requireNonNull(model);
            return this;
        }

        public Builder tool(Tool tool, ExecutionMode mode) {
            return tool(tool.withMode(mode));
        }

        public Builder tool(Tool tool) {
            ToolRegistry.register(tools, tool);
            return this;
        }

        public Builder workspace(Workspace workspace) {
            this.workspace = Objects.requireNonNull(workspace);
            return this;
        }

        public Builder runtime(HarnessRuntime.Plan plan) {
            this.plan = Objects.requireNonNull(plan);
            return this;
        }

        /** One stage with this session's registered tools, subject to the usual per-turn restrictions. */
        public Builder agent(AgentDefinition definition) {
            return agent(definition, (request, finish) -> true);
        }

        public Builder agent(AgentDefinition definition, BiPredicate<ModelRequest, Decision.Finish> acceptance) {
            Objects.requireNonNull(definition);
            Objects.requireNonNull(acceptance);
            agentPlan = (task, names) -> {
                var role = new Role(definition.name(), definition.prompt(), names);
                return List.of(new HarnessRuntime.Stage(role, task, acceptance));
            };
            return this;
        }

        private HarnessRuntime.Plan executionPlan() {
            if (agentPlan != null && plan != null) {
                throw new IllegalStateException("Choose either agent or runtime");
            }
            if (agentPlan != null) return agentPlan;
            return plan != null ? plan : HarnessRuntime.single();
        }

        /** Per-run maximum for independent, explicitly parallel calls. */
        public Builder maxConcurrency(int count) {
            instance.tools(t -> t.maxConcurrency(count));
            return this;
        }

        public Builder maxCallsPerTurn(int count) {
            instance.tools(t -> t.maxCallsPerTurn(count));
            return this;
        }

        /** Number of conflicting decisions that may be followed by another model request. No automatic retries. */
        public Builder maxConflictReplans(int count) {
            instance.runtime(r -> r.maxConflictReplans(count));
            return this;
        }

        public Builder maxToolCalls(int count) {
            instance.tools(t -> t.maxToolCalls(count));
            return this;
        }

        /** Shared by all stages of a single run. */
        public Builder maxTurns(int maxTurns) {
            instance.runtime(r -> r.maxTurns(maxTurns));
            return this;
        }

        /** Sum of block text lengths, measured in UTF-16 units, not model tokens. */
        public Builder contextBudget(int budget) {
            instance.context(c -> c.maxContextUnits(budget));
            return this;
        }

        /**
         * After selection and authorization, estimate the full outbound input, including any
         * host templates, history and protocol encoding. Use the same units for the window,
         * input estimate and output reservation. This check never truncates selected content.
         */
        public Builder requestBudget(long window, long reservedOutput, ToLongFunction<ModelRequest> estimate) {
            Objects.requireNonNull(estimate);
            return requestBudgetForTurn(window, reservedOutput, (request, budget) -> estimate.applyAsLong(request));
        }

        /** Replaces any earlier request window, including one installed by requestBudget. */
        public Builder requestBudgetForTurn(long window, long reservedOutput,
                                            ToLongBiFunction<ModelRequest, TurnBudget> estimate) {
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
        public Builder stopOnToolFailure() {
            return failurePolicy(ToolFailurePolicy.STOP);
        }

        public Builder failurePolicy(ToolFailurePolicy policy) {
            instance.tools(t -> t.failurePolicy(policy));
            return this;
        }

        public Builder traceLevel(TraceLevel level) {
            instance.observation(o -> o.traceLevel(level));
            return this;
        }

        /** Diagnostic events contain no host DTOs, tool arguments or exception details. */
        public Builder observe(Consumer<? super RunEvent> listener) {
            observer = Objects.requireNonNull(listener);
            return this;
        }

        private Consumer<? super RunEvent> diagnostics(TraceLevel level) {
            var listener = observer;
            if (listener == null || level == TraceLevel.TOOLS) return listener;
            return event -> {
                if (!(event instanceof RunEvent.ToolFinished)) listener.accept(event);
            };
        }

        private UnaryOperator<AgentLoop> loopSettings(ResolvedHarnessOptions options) {
            var setup = requestBudget.andThen(repetitions);
            var listener = diagnostics(options.observation().traceLevel());
            boolean failFast = options.tools().failurePolicy() == ToolFailurePolicy.STOP;
            return base -> {
                var loop = setup.apply(base);
                if (failFast) loop = loop.stoppingOnToolFailure();
                return listener == null ? loop : loop.observing(listener);
            };
        }

        public Harness build() { return new Harness(this); }
    }
}
