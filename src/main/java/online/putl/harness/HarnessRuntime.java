package online.putl.harness;

import online.putl.harness.approval.Approval;
import online.putl.harness.client.*;
import online.putl.harness.core.*;
import online.putl.harness.core.port.TurnRuntime;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;

import static online.putl.harness.core.RunResult.Status.*;

/** A run uses one turn budget and passes only explicitly published artifacts between stages. */
public final class HarnessRuntime {
    private HarnessRuntime() {}

    @FunctionalInterface
    public interface Plan {
        List<Stage> stages(String task, Set<String> registeredTools);
    }

    public record Stage(Role role, String task, BiPredicate<TurnRequest, Decision.Finish> acceptance) {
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

    static Plan single(String name, String prompt, BiPredicate<TurnRequest, Decision.Finish> acceptance) {
        return (task, tools) -> List.of(new Stage(new Role(name, prompt, tools), task, acceptance));
    }

    public static Plan sequence(Role... roles) {
        var order = List.of(roles);
        if (order.isEmpty()) throw new IllegalArgumentException("Missing roles");
        return (task, tools) -> order.stream().map(role -> new Stage(role, task)).toList();
    }

    record Runner(Function<Supplier<? extends TurnRuntime>, AgentLoop> loops, Plan plan, int maxTurns,
                  ToolRun.Limits limits, int contextBudget, boolean singleRole) {
        RunResult run(WorkspaceContext workspace, TaskRequest task, Approval approval, RunCall call,
                      ConversationJournal journal, Continuation resume, Optional<String> mode, SessionSkills skills) {
            var stages = List.copyOf(plan.stages(task.text(), workspace.toolNames()));
            int start = resume == null ? 0 : resume.stage();
            if (start >= stages.size()) throw new IllegalStateException("Missing stage");
            if (resume != null && (!resume.role().equals(stages.get(start).role().id())
                    || !resume.stageTask().equals(stages.get(start).task()))) {
                throw new IllegalStateException("Cannot resume a different stage");
            }
            var channel = workspace.communication();
            var artifacts = resume == null ? new ArtifactStore(Map.of()) : new ArtifactStore(resume.artifacts());
            var metadata = new ArrayList<>();
            int remaining = resume == null ? maxTurns : Math.min(maxTurns, resume.turn().maxTurns());
            try (var toolRun = new ToolRun(limits)) {
                for (int i = start; ; i++) {
                    // Do not expose a previous stage's private result when the next stage cannot start.
                    if (remaining == 0) {
                        return new RunResult(TURN_LIMIT, "Turn limit reached", OptionalLong.empty(), List.of(), List.of())
                                .withEarlierMetadata(metadata);
                    }
                    var stage = stages.get(i);
                    var role = stage.role();
                    var resources = workspace.resources(role, i == 0 ? task.targets() : List.of());
                    if (resume != null) resources.restore(resume.resources());
                    var turns = workspace.stage(role, stage.task(), artifacts, resources, approval);
                    var exchange = journal.stage(singleRole, resume, resources, skills);
                    var loop = loops.apply(turns)
                            .authorizingRequests(workspace::canSend)
                            .requiring(stage.acceptance());
                    var result = loop.runStage(stage.task(), remaining, channel::cancelled,
                            channel == Communication.NONE ? null : delta -> channel.progress(role, delta),
                            toolRun, call, exchange, contextBudget);
                    if (result.status() == NEEDS_INPUT && exchange.pending() != null) {
                        journal.pause(new Continuation(result.pauseReference().orElseThrow(), task, mode,
                                skills == null ? List.of() : skills.active(), i, role.id(), stage.task(),
                                artifacts.snapshot(), resources.snapshot(), exchange.pending()));
                    }
                    if (result.status() != COMPLETED || i + 1 == stages.size()) return result.withEarlierMetadata(metadata);
                    metadata.addAll(result.metadata(Object.class));
                    remaining -= result.trace().size() + (resume == null ? 0 : resume.turn().turn());
                    resume = null;
                }
            }
        }
    }
}
