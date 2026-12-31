package online.putl.harness.core;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.observability.RunEvent.ToolOutcome;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

import static online.putl.harness.runtime.observation.Observation.Status.*;

/** One decision. Only the loop thread binds, admits and merges. Workers own disjoint slots. */
final class ToolBatch {
    private final TurnRuntime turn;
    private final ModelRequest request;
    private final RunOutput output;
    private final ToolRun run;
    private final boolean failFast;
    private final List<Slot> slots = new ArrayList<>();
    private final Semaphore completed = new Semaphore(0);
    private final Cancellation cancellation;
    private boolean interrupted;

    ToolBatch(TurnRuntime turn, ModelRequest request, RunOutput output, ToolRun run, boolean failFast) {
        this.turn = turn;
        this.request = request;
        this.output = output;
        this.cancellation = new Cancellation(output);
        this.run = run;
        this.failFast = failFast;
    }

    // A retained invocation must not retain the batch, other private inputs or the workspace.
    private static final class Cancellation implements BooleanSupplier {
        private final RunOutput output;
        private volatile boolean stopping;

        Cancellation(RunOutput output) { this.output = output; }
        @Override public boolean getAsBoolean() { return stopping || output.getAsBoolean(); }
    }

    List<Slot> execute(List<Decision.Use> calls, List<ExecutionMode> modes) {
        for (int i = 0; i < calls.size(); i++) slots.add(new Slot(i, modes.get(i)));
        int active = 0;
        try {
            for (var slot : slots) {
                boolean parallel = run.concurrency() > 1 && ToolScheduler.parallel(modes, slot.index);
                // Wait for one free worker or drain the whole group before a serial barrier.
                int waitFor = parallel ? Math.max(0, active + 1 - run.concurrency()) : active;
                if (waitFor > 0) completed.acquire(waitFor);
                active -= waitFor;
                if (cancellation.getAsBoolean()) break;
                try {
                    slot.bind(calls.get(slot.index));
                    if (cancellation.getAsBoolean()) {
                        slot.close();
                        break;
                    }
                    if (parallel && slot.dispatch.parallel()) {
                        run.submit(slot::executeOnWorker);
                        active++;
                    } else slot.execute();
                } catch (RuntimeException | Error failure) {
                    slot.error = failure;
                    slot.close();
                    cancellation.stopping = true;
                    break;
                }
            }
        } catch (InterruptedException stop) {
            interrupted = true;
            cancellation.stopping = true;
        } catch (RuntimeException | Error problem) {
            cancellation.stopping = true;
            throw problem;
        } finally {
            // Cancelling a Future cannot prove the worker has left the host handler.
            if (active != 0) completed.acquireUninterruptibly(active);
        }
        if (interrupted) Thread.currentThread().interrupt();
        return slots;
    }

    /** Called only after publishing real observations, including those returned during cancellation. */
    void checkTermination() {
        for (var slot : slots) if (slot.error instanceof Error fatal) throw fatal;
        if (output.getAsBoolean() || interrupted) throw new CancellationException();
        for (var slot : slots) {
            if (slot.error instanceof RuntimeException cause && !(cause instanceof CancellationException)) throw cause;
        }
        // Cancellation of a sibling never replaces an explicit failure.
        for (var slot : slots) if (slot.stopsRun()) return;
        if (cancellation.stopping) throw new CancellationException();
    }

    final class Slot {
        final int index;
        private final ExecutionMode mode;
        private TurnRuntime.Dispatch dispatch;
        private RunOutput.Channel channel;
        private Tool.Attempt attempt;
        private long start;
        long elapsed;
        private Observation raw;
        private Throwable error;
        Tool.Result result;

        Slot(int index, ExecutionMode mode) {
            this.index = index;
            this.mode = mode;
        }

        private void bind(Decision.Use use) {
            start = System.nanoTime();
            channel = output.enabled() ? output.openTool(request.turn(), index) : null;
            attempt = new Tool.Attempt(text -> {
                if (channel != null && !cancellation.stopping) channel.accept(text);
            }, use.data().value());
            dispatch = turn.bind(request, use.call(), attempt, cancellation);
        }

        private void executeOnWorker() {
            try { execute(); }
            finally { completed.release(); }
        }

        private void execute() {
            try {
                raw = dispatch.work().get();
                result = attempt.takeResult().orElse(null);
                if (stopsRun()) cancellation.stopping = true;
            } catch (RuntimeException | Error problem) {
                error = problem;
                cancellation.stopping = true;
            } finally {
                close();
            }
        }

        private void close() {
            if (attempt != null) attempt.close();
            if (channel != null) channel.close();
            elapsed = System.nanoTime() - start;
        }

        Observation merge() {
            return raw == null ? null : dispatch.merge().apply(raw);
        }

        boolean terminalViolation() {
            return mode != ExecutionMode.SINGLE && result != null
                    && (result.pauseReference().isPresent() || result.completion().isPresent());
        }

        private boolean stopsRun() {
            return terminalViolation() || failFast && raw != null && raw.status() == FAILED;
        }

        ToolOutcome outcome() {
            if (raw != null && (raw.status() == SUCCESS || raw.status() == CONFLICT)) return ToolOutcome.RETURNED;
            if (attempt == null || !attempt.started()) return ToolOutcome.NOT_STARTED;
            return raw != null && raw.status() == DENIED ? ToolOutcome.RETURNED : ToolOutcome.UNCERTAIN;
        }

        RunResult.Failure failure() {
            if (raw != null && raw.status() == FAILED) {
                return new RunResult.Failure(attempt.started() ? RunResult.Failure.Source.TOOL_EXECUTION
                        : RunResult.Failure.Source.TOOL_AUTHORIZATION, attempt.takeFailure());
            }
            return null;
        }
    }
}
