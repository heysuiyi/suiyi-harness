package online.putl.harness.v2;

import online.putl.harness.client.ModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolCatalog;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Reusable host configuration. No user, current directory or session state is bound here. */
public final class Harness {
    private final ModelClient model;
    private final Workspace workspace;
    private final List<Tool> tools;
    private final HarnessRuntime runtime;
    private final int maxTurns;
    private final int budget;

    private Harness(Builder builder) {
        if (builder.model == null) throw new IllegalStateException("Missing model");
        model = builder.model;
        workspace = builder.workspace;
        var collected = new LinkedHashMap<>(builder.tools);
        workspace.tools().forEach(tool -> ToolCatalog.register(collected, tool.spec().name(), tool));
        tools = List.copyOf(collected.values());
        runtime = builder.runtime;
        maxTurns = builder.maxTurns;
        budget = builder.budget;
    }

    public static Builder builder() { return new Builder(); }

    public Session open(Object... inputs) {
        var context = new WorkspaceContext(List.of(inputs), tools);
        try {
            workspace.prepare(context);
            context.initialize();
            return new Session(context, model, runtime, maxTurns, budget);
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
        private HarnessRuntime runtime = HarnessRuntime.single();
        private int maxTurns = 16;
        private int budget = 64 * 1024;

        public Builder model(ModelClient model) {
            this.model = Objects.requireNonNull(model);
            return this;
        }

        public Builder tool(Tool tool) {
            ToolCatalog.register(tools, tool.spec().name(), tool);
            return this;
        }

        public Builder workspace(Workspace workspace) {
            this.workspace = Objects.requireNonNull(workspace);
            return this;
        }

        public Builder runtime(HarnessRuntime runtime) {
            this.runtime = Objects.requireNonNull(runtime);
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

        public Harness build() { return new Harness(this); }
    }
}
