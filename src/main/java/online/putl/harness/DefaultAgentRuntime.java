package online.putl.harness;

import online.putl.harness.core.*;
import java.util.*;

import static online.putl.harness.core.RunResult.Status.*;

/** One budget per submission. Private stage results travel only via explicit artifacts. */
record DefaultAgentRuntime(AgentRuntime.LoopFactory loops, AgentPlan plan, int maxTurns, ToolRun.Limits limits,
                           int contextBudget, boolean singleRole, boolean model) implements AgentRuntime {
    @Override public RunResult run(WorkspaceContext workspace, Submission submission) {
        var task = submission.task();
        var approval = submission.approval();
        var call = submission.call();
        var journal = submission.journal();
        var resume = submission.resume();
        var skills = submission.skills();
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
                var exchange = journal.stage(singleRole, model, task.independent(), resume, resources, skills);
                var loop = loops.create(turns)
                        .authorizingRequests(workspace::canSend)
                        .requiring(stage.acceptance());
                var result = loop.runStage(stage.task(), remaining, channel::cancelled,
                        channel == Communication.NONE ? null : delta -> channel.progress(role, delta),
                        toolRun, call, exchange, contextBudget);
                if (result.status() == NEEDS_INPUT && exchange.pending() != null) {
                    journal.pause(new Continuation(result.pauseReference().orElseThrow(), task, submission.approvalMode(),
                            skills == null ? List.of() : skills.active(), i, role.id(), stage.task(),
                            artifacts.snapshot(), resources.snapshot(), exchange.pending()));
                }
                if (result.status() != COMPLETED) return result.withEarlierMetadata(metadata);
                if (i + 1 == stages.size()) {
                    journal.accept(result);
                    return result.withEarlierMetadata(metadata);
                }
                metadata.addAll(result.metadata(Object.class));
                remaining -= result.trace().size() + (resume == null ? 0 : resume.turn().turn());
                resume = null;
            }
        }
    }
}
