package online.putl.harness.orchestration;

import online.putl.harness.core.AgentLoop;
import online.putl.harness.core.RunResult;
import online.putl.harness.core.StreamDelta;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * A host-defined sequence of isolated runs. Stages publish through their own workspace
 * permissions. No prompts, model replies or observations are forwarded to another agent.
 */
public final class Workflow {
    public record Stage(String name, AgentLoop agent, String task, int maxTurns) {
        public Stage {
            Objects.requireNonNull(agent);
            if (name.isBlank() || task.isBlank() || maxTurns < 1) throw new IllegalArgumentException("Invalid stage");
        }
    }

    public record Outcome(String stage, RunResult result) {}

    /** nextStage is the name of the first incomplete stage, or empty after success. */
    public record Result(RunResult.Status status, String nextStage, List<Outcome> outcomes) {
        public Result {
            outcomes = List.copyOf(outcomes);
        }
    }

    private final List<Stage> stages;

    public Workflow(List<Stage> stages) {
        this.stages = List.copyOf(stages);
        if (this.stages.isEmpty()) throw new IllegalArgumentException("Missing stage");
        var names = new HashSet<String>();
        for (var stage : this.stages) {
            if (!names.add(stage.name())) throw new IllegalArgumentException("Duplicate stage: " + stage.name());
        }
    }

    public Result run(int totalTurns) {
        return run(totalTurns, () -> false);
    }

    public Result run(int totalTurns, BooleanSupplier cancelled) {
        return execute(totalTurns, cancelled, null);
    }

    /** Deliver each stage's private previews to this host call only. */
    public Result runStreaming(int totalTurns, BiConsumer<String, StreamDelta> receiver) {
        return runStreaming(totalTurns, () -> false, receiver);
    }

    public Result runStreaming(int totalTurns, BooleanSupplier cancelled, BiConsumer<String, StreamDelta> receiver) {
        return execute(totalTurns, cancelled, Objects.requireNonNull(receiver));
    }

    private Result execute(int totalTurns, BooleanSupplier cancelled, BiConsumer<String, StreamDelta> receiver) {
        if (totalTurns < 1) throw new IllegalArgumentException("Invalid total turn limit");
        Objects.requireNonNull(cancelled);
        var outcomes = new ArrayList<Outcome>();
        int remaining = totalTurns;
        for (var stage : stages) {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
                return new Result(RunResult.Status.CANCELLED, stage.name(), outcomes);
            }
            if (remaining == 0) return new Result(RunResult.Status.TURN_LIMIT, stage.name(), outcomes);
            int limit = Math.min(stage.maxTurns(), remaining);
            var result = receiver == null
                    ? stage.agent().run(stage.task(), limit, cancelled)
                    : stage.agent().runStreaming(stage.task(), limit, cancelled, d -> receiver.accept(stage.name(), d));
            outcomes.add(new Outcome(stage.name(), result));
            if (result.status() != RunResult.Status.COMPLETED) {
                return new Result(result.status(), stage.name(), outcomes);
            }
            remaining -= result.trace().size();
        }
        return new Result(RunResult.Status.COMPLETED, "", outcomes);
    }
}
