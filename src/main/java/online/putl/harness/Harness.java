package online.putl.harness;

import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.core.RunResult;
import online.putl.harness.core.ToolRun;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.resource.WorkspaceHandle;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import java.util.function.UnaryOperator;

/** Reusable host configuration. No user, current directory or session state is bound here. */
public final class Harness {
    private final Workspace workspace;
    private final Map<String, Tool> tools;
    private final HarnessRuntime runtime;
    private final int budget;

    private Harness(Builder builder) {
        if (builder.model == null) throw new IllegalStateException("Missing model");
        workspace = builder.workspace;
        var collected = new LinkedHashMap<>(builder.tools);
        workspace.tools().forEach(tool -> ToolRegistry.register(collected, tool));
        tools = Map.copyOf(collected);
        var limits = new ToolRun.Limits(builder.maxCallsPerTurn,
                builder.maxToolCalls == 0 ? builder.maxTurns : builder.maxToolCalls, builder.maxConflictReplans,
                builder.maxConcurrency);
        runtime = new HarnessRuntime(builder.model, builder.plan, builder.maxTurns, limits, builder.loopSettings());
        budget = builder.budget;
    }

    public static Builder builder() { return new Builder(); }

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
            context.initialize(budget);
            return new Session(context, runtime, release);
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
        private HarnessRuntime.Plan plan = HarnessRuntime.single();
        private int maxTurns = 16;
        private int maxCallsPerTurn = 1;
        private int maxToolCalls;
        private int maxConflictReplans = 1;
        private int maxConcurrency = 1;
        private int budget = 64 * 1024;
        private UnaryOperator<AgentLoop> requestBudget = UnaryOperator.identity();
        private UnaryOperator<AgentLoop> repetitions = UnaryOperator.identity();
        private Consumer<? super RunEvent> observer;
        private boolean stopOnToolFailure;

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

        /** Per-run maximum for independent, explicitly parallel calls. */
        public Builder maxConcurrency(int count) {
            if (count < 1) throw new IllegalArgumentException("Invalid concurrency");
            maxConcurrency = count;
            return this;
        }

        public Builder maxCallsPerTurn(int count) {
            if (count < 1) throw new IllegalArgumentException("Invalid calls per turn");
            maxCallsPerTurn = count;
            return this;
        }

        /** Number of conflicting decisions that may be followed by another model request. No automatic retries. */
        public Builder maxConflictReplans(int count) {
            if (count < 0) throw new IllegalArgumentException("Invalid conflict budget");
            maxConflictReplans = count;
            return this;
        }

        public Builder maxToolCalls(int count) {
            if (count < 1) throw new IllegalArgumentException("Invalid tool budget");
            maxToolCalls = count;
            return this;
        }

        /** Shared by all stages of a single run. */
        public Builder maxTurns(int maxTurns) {
            if (maxTurns < 1) throw new IllegalArgumentException("Invalid turn limit");
            this.maxTurns = maxTurns;
            return this;
        }

        /** Sum of block text lengths, measured in UTF-16 units, not model tokens. */
        public Builder contextBudget(int budget) {
            if (budget < 1) throw new IllegalArgumentException("Invalid context budget");
            this.budget = budget;
            return this;
        }

        /**
         * After selection and authorization, estimate the full outbound input, including any
         * host templates, history and protocol encoding. Use the same units for the window,
         * input estimate and output reservation. This check never truncates selected content.
         */
        public Builder requestBudget(long window, long reservedOutput, ToLongFunction<ModelRequest> estimate) {
            if (window <= 0 || reservedOutput < 0 || reservedOutput > window) {
                throw new IllegalArgumentException("Invalid model window or output reservation");
            }
            Objects.requireNonNull(estimate);
            requestBudget = loop -> loop.withRequestBudget(window, reservedOutput, estimate);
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
            stopOnToolFailure = true;
            return this;
        }

        /** Diagnostic events contain no host DTOs, tool arguments or exception details. */
        public Builder observe(Consumer<? super RunEvent> listener) {
            observer = Objects.requireNonNull(listener);
            return this;
        }

        private UnaryOperator<AgentLoop> loopSettings() {
            var setup = requestBudget.andThen(repetitions);
            var listener = observer;
            boolean failFast = stopOnToolFailure;
            return base -> {
                var loop = setup.apply(base);
                if (failFast) loop = loop.stoppingOnToolFailure();
                return listener == null ? loop : loop.observing(listener);
            };
        }

        public Harness build() { return new Harness(this); }
    }
}
