package online.putl.harness.v2;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.orchestration.Workflow;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/** An open workspace. Runs are sequential within a session and independent across sessions. */
public final class Session implements AutoCloseable {
    private WorkspaceContext context;
    private final ModelClient model;
    private final HarnessRuntime runtime;
    private final int maxTurns;
    private AgentRuntime agents;
    private ToolRegistry tools;
    private boolean running;

    Session(WorkspaceContext context, ModelClient model, HarnessRuntime runtime, int maxTurns, int budget) {
        this.context = context;
        this.model = model;
        this.runtime = runtime;
        this.maxTurns = maxTurns;
        var artifacts = new online.putl.harness.Workspace("Complete the current task.", "", Map.of());
        var assembler = new ContextAssembler(budget, block -> block.text().length(), context.contributors());
        agents = new AgentRuntime(artifacts, assembler);
        tools = context.registry();
    }

    public RunResult run(String task) {
        if (task.isBlank()) throw new IllegalArgumentException("Empty task");
        // Do not hold the session monitor while waiting on a host channel or a model.
        synchronized (this) {
            if (context == null || running) throw new IllegalStateException("Session is closed or busy");
            running = true;
        }
        try {
            return execute(task);
        } finally {
            synchronized (this) {
                running = false;
            }
        }
    }

    private RunResult execute(String task) {
        var stages = new ArrayList<Workflow.Stage>();
        var roles = new HashMap<String, Role>();
        for (var step : runtime.plan(task, context.toolNames())) {
            var role = step.actor().role();
            var name = stages.size() + "/" + role.id();
            roles.put(name, role);
            var agent = agents.agentWithView(step.actor(), () -> context.view(role, step.task()), tools, model,
                            span -> context.record(role, span))
                    .authorizingRequests(context::canSend)
                    .requiring(step.acceptance());
            stages.add(new Workflow.Stage(name, agent, step.task(), maxTurns));
        }
        var channel = context.communication();
        var result = new Workflow(stages).runStreaming(maxTurns, channel::cancelled,
                (stage, delta) -> channel.progress(roles.get(stage), delta));
        var outcomes = result.outcomes();
        // A stop between stages has no result of its own. Never return the preceding actor's data.
        if (!result.nextStage().isEmpty() && (outcomes.isEmpty()
                || !outcomes.get(outcomes.size() - 1).stage().equals(result.nextStage()))) {
            return new RunResult(result.status(), result.status().name(), OptionalLong.empty(), List.of(), List.of());
        }
        return outcomes.get(outcomes.size() - 1).result();
    }

    @Override
    public void close() {
        WorkspaceContext closing;
        synchronized (this) {
            if (running) throw new IllegalStateException("Session still running");
            if (context == null) return;
            closing = context;
            context = null;
            agents = null;
            tools = null;
        }
        closing.close();
    }
}
