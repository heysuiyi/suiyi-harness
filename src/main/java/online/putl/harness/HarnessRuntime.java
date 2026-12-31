package online.putl.harness;

import online.putl.harness.approval.Approval;
import online.putl.harness.client.*;
import online.putl.harness.core.*;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;

import static online.putl.harness.core.RunResult.Status.*;

/** A run uses one turn budget and passes only explicitly published artifacts between stages. */
public final class HarnessRuntime {
    private HarnessRuntime() {}

    @FunctionalInterface
    public interface Plan {
        List<Stage> stages(String task, Set<String> registeredTools);
    }

    public record Stage(Role role, String task, BiPredicate<ModelRequest, Decision.Finish> acceptance) {
        public Stage {
            Objects.requireNonNull(role);
            Objects.requireNonNull(acceptance);
            if (task.isBlank()) throw new IllegalArgumentException("Empty stage task");
        }

        public Stage(Role role, String task) {
            this(role, task, (request, finish) -> true);
        }
    }

    public static Plan single() { return single("assistant", "", (request, finish) -> true); }

    static Plan single(String name, String prompt, BiPredicate<ModelRequest, Decision.Finish> acceptance) {
        return (task, tools) -> List.of(new Stage(new Role(name, prompt, tools), task, acceptance));
    }

    public static Plan sequence(Role... roles) {
        var order = List.of(roles);
        if (order.isEmpty()) throw new IllegalArgumentException("Missing roles");
        return (task, tools) -> order.stream().map(role -> new Stage(role, task)).toList();
    }

    record Runner(ModelClient model, Plan plan, int maxTurns, ToolRun.Limits limits,
                  Function<AgentLoop, AgentLoop> configure) {
        RunResult run(WorkspaceContext workspace, TaskRequest task, Approval approval) {
            try (var toolRun = new ToolRun(limits)) {
                return run(workspace, task, toolRun, approval);
            }
        }

        private RunResult run(WorkspaceContext workspace, TaskRequest task, ToolRun toolRun, Approval approval) {
            var stages = List.copyOf(plan.stages(task.text(), workspace.toolNames())).iterator();
            var targets = task.targets();
            if (!stages.hasNext()) throw new IllegalArgumentException("Missing stages");
            var channel = workspace.communication();
            var artifacts = new ArtifactStore(Map.of());
            var metadata = new ArrayList<>();
            int remaining = maxTurns;
            while (true) {
                // Do not expose a previous stage's private result when the next stage cannot start.
                if (remaining == 0) {
                    return new RunResult(TURN_LIMIT, "Turn limit reached", OptionalLong.empty(), List.of(), List.of())
                            .withEarlierMetadata(metadata);
                }
                var stage = stages.next();
                var role = stage.role();
                var turns = workspace.stage(role, stage.task(), artifacts, targets, approval);
                targets = List.of();
                var loop = configure.apply(new AgentLoop(turns, model))
                        .authorizingRequests(workspace::canSend)
                        .requiring(stage.acceptance());
                var result = loop.runStage(stage.task(), remaining, channel::cancelled,
                        channel == Communication.NONE ? null : delta -> channel.progress(role, delta), toolRun);
                if (result.status() != COMPLETED || !stages.hasNext()) return result.withEarlierMetadata(metadata);
                metadata.addAll(result.metadata(Object.class));
                remaining -= result.trace().size();
            }
        }
    }
}
