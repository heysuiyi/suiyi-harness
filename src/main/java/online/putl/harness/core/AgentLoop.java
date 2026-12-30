package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.client.TurnBudget;
import online.putl.harness.core.RunResult.Failure;
import online.putl.harness.core.RunResult.Failure.Source;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.observability.InputTrace;
import online.putl.harness.observability.RunEvent.ToolOutcome;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.ExecutionMode;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongBiFunction;
import java.util.function.ToLongFunction;

import static online.putl.harness.core.RunResult.Status.*;

/** A synchronous loop. Every run owns its history, call ids and input trace. */
public final class AgentLoop {
    private record RequestChecks(Predicate<ModelRequest> authorized, BiPredicate<ModelRequest, TurnBudget> fits) {
        static final RequestChecks NONE = new RequestChecks(r -> true, (r, budget) -> true);
    }

    private final Supplier<? extends TurnRuntime> runtime;
    private final ModelClient client;
    private final BiPredicate<ModelRequest, Decision.Finish> acceptance;
    private final Consumer<? super RunEvent> observer;
    private final RequestChecks requests;
    private record ToolPolicy(RepetitionGuard repetitions, boolean stopOnFailure) {}
    private final ToolPolicy tools;

    public AgentLoop(Supplier<? extends TurnRuntime> runtime, ModelClient client) {
        this(runtime, client, (request, proposal) -> true, null, RequestChecks.NONE, new ToolPolicy(null, false));
    }

    private AgentLoop(Supplier<? extends TurnRuntime> runtime, ModelClient client,
                      BiPredicate<ModelRequest, Decision.Finish> acceptance,
                      Consumer<? super RunEvent> observer, RequestChecks requests,
                      ToolPolicy tools) {
        this.acceptance = acceptance;
        this.observer = observer;
        this.requests = requests;
        this.tools = tools;
        this.runtime = Objects.requireNonNull(runtime);
        this.client = Objects.requireNonNull(client);
    }

    /** Add a host-side completion check before any workspace writes. */
    public AgentLoop requiring(BiPredicate<ModelRequest, Decision.Finish> check) {
        return new AgentLoop(runtime, client, acceptance.and(check), observer, requests, tools);
    }

    /** Require permission to send the assembled request, including any selected tool history. */
    public AgentLoop authorizingRequests(Predicate<ModelRequest> check) {
        var checks = new RequestChecks(requests.authorized().and(check), requests.fits());
        return new AgentLoop(runtime, client, acceptance, observer, checks, tools);
    }

    /** Estimate the whole protocol input once per check. The output reservation uses the same units. */
    public AgentLoop withRequestBudget(long window, long reservedOutput, ToLongFunction<ModelRequest> estimate) {
        Objects.requireNonNull(estimate);
        return withRequestBudgetForTurn(window, reservedOutput, (request, budget) -> estimate.applyAsLong(request));
    }

    /** Estimate using the same request and remaining limits as the model client. */
    public AgentLoop withRequestBudgetForTurn(long window, long reservedOutput,
                                              ToLongBiFunction<ModelRequest, TurnBudget> estimate) {
        if (window <= 0 || reservedOutput < 0 || reservedOutput > window) {
            throw new IllegalArgumentException("Invalid model window or output reservation");
        }
        Objects.requireNonNull(estimate);
        var fits = requests.fits().and((request, budget) -> {
            long input = estimate.applyAsLong(request, budget);
            if (input < 0) throw new IllegalArgumentException("Negative request cost");
            return input <= window - reservedOutput;
        });
        var checks = new RequestChecks(requests.authorized(), fits);
        return new AgentLoop(runtime, client, acceptance, observer, checks, tools);
    }

    /** Stop before repeating a deterministic read after consecutive identical successes. */
    public AgentLoop stoppingOnRepetition(int sameResults, Set<String> tools) {
        return new AgentLoop(runtime, client, acceptance, observer, requests,
                new ToolPolicy(new RepetitionGuard(sameResults, tools), this.tools.stopOnFailure()));
    }

    /** Stop on an authorization or handler exception instead of asking the model to recover. */
    public AgentLoop stoppingOnToolFailure() {
        return new AgentLoop(runtime, client, acceptance, observer, requests,
                new ToolPolicy(tools.repetitions(), true));
    }

    /** Return a loop with a synchronous diagnostic listener. Replaces any prior listener. */
    public AgentLoop observing(Consumer<? super RunEvent> listener) {
        return new AgentLoop(runtime, client, acceptance, Objects.requireNonNull(listener), requests, tools);
    }

    public RunResult run(String task, int maxTurns) {
        return run(task, maxTurns, () -> false);
    }

    /** Standalone entry point with the legacy one-call budget. */
    public RunResult run(String task, int maxTurns, BooleanSupplier cancelled) {
        return execute(task, maxTurns, cancelled, null);
    }

    /** Receive private previews as they are produced. The returned result remains authoritative. */
    public RunResult runStreaming(String task, int maxTurns, Consumer<? super StreamDelta> receiver) {
        return runStreaming(task, maxTurns, () -> false, receiver);
    }

    public RunResult runStreaming(String task, int maxTurns, BooleanSupplier cancelled,
                                  Consumer<? super StreamDelta> receiver) {
        return execute(task, maxTurns, cancelled, Objects.requireNonNull(receiver));
    }

    private RunResult execute(String task, int maxTurns, BooleanSupplier cancelled,
                              Consumer<? super StreamDelta> receiver) {
        try (var run = new ToolRun(new ToolRun.Limits(1, maxTurns, 1, 1))) {
            return runStage(task, maxTurns, cancelled, receiver, run);
        }
    }

    public RunResult runStage(String task, int maxTurns, BooleanSupplier cancelled,
                              Consumer<? super StreamDelta> receiver, ToolRun budgets) {
        if (task.isBlank() || maxTurns < 1) throw new IllegalArgumentException("Invalid task or turn limit");
        Objects.requireNonNull(cancelled);
        var run = new Execution(observer, cancelled, receiver, budgets);
        try (run.output) {
            var result = runChecked(run, task, maxTurns);
            run.finish(result.status());
            return result;
        }
    }

    private RunResult runChecked(Execution run, String task, int maxTurns) {
        try {
            return decide(run, task, maxTurns);
        } catch (ContextAssembler.BudgetExceeded limit) {
            return run.stop(CONTEXT_LIMIT, limit.getMessage());
        } catch (ConcurrentModificationException conflict) {
            return run.stop(CONFLICT, "Workspace or required input changed");
        } catch (SecurityException denied) {
            return run.stop(DENIED, "Action denied");
        } catch (CancellationException cancelledRun) {
            if (run.output.failed()) {
                run.failure = new Failure(Source.OUTPUT, Optional.empty());
                return run.stop(RUNTIME_FAILED, "Output delivery failed");
            }
            return run.stop(CANCELLED, "Run cancelled");
        } catch (RuntimeException failure) {
            // Preserve completed exchanges even if a later environment refresh or host callback fails.
            run.failure = new Failure(Source.RUNTIME, Optional.of(failure));
            return run.stop(RUNTIME_FAILED, "Runtime operation failed");
        }
    }

    private RunResult decide(Execution run, String task, int maxTurns) {
        var stop = run.output;
        var seen = new HashSet<String>();
        var repetitions = tools.repetitions() == null ? null : tools.repetitions().new Tracker();
        for (int i = 0; i < maxTurns; i++) {
            checkCancellation(stop);
            var turn = runtime.get();
            var request = turn.prepare(task, i + 1, maxTurns, List.copyOf(run.history), stop, run.budgets.hint());
            long version = request.context().version();
            turn.checkVersion(version);
            checkCancellation(stop);
            boolean authorized = requests.authorized().test(request);
            checkCancellation(stop);
            if (!authorized) return run.stop(DENIED, "Model request denied");
            var budget = run.budgets.snapshot(maxTurns - i);
            boolean fits = requests.fits().test(request, budget);
            turn.checkVersion(version);
            checkCancellation(stop);
            if (!fits) return run.stop(CONTEXT_LIMIT, "Model request exceeds the available window");

            run.trace.add(InputTrace.from(request));
            Decision decision;
            try {
                decision = askModel(request, budget, run.output);
            } catch (CancellationException cancelledCall) {
                throw cancelledCall;
            } catch (RuntimeException clientError) {
                checkCancellation(stop);
                run.failure = new Failure(Source.MODEL, Optional.of(clientError));
                return run.stop(MODEL_FAILED, "Model request failed");
            }
            run.recordMetadata(decision);
            checkCancellation(stop);
            turn.checkVersion(version);
            if (decision instanceof Decision.Use || decision instanceof Decision.Batch) {
                var calls = decision instanceof Decision.Use one ? List.of(one) : ((Decision.Batch) decision).calls();
                for (var use : calls) {
                    if (!seen.add(use.call().id())) return run.stop(DUPLICATE_CALL, "Call id already used");
                }
                if (calls.size() > run.budgets.available()) return run.stop(TOOL_LIMIT, "Tool call limit reached");
                var visible = new HashSet<String>();
                request.tools().forEach(t -> visible.add(t.name()));
                var modes = calls.stream().map(use -> visible.contains(use.call().name())
                        ? turn.mode(use.call().name()) : ExecutionMode.SERIAL).toList();
                if (calls.size() > 1 && modes.contains(ExecutionMode.SINGLE)) {
                    return run.stop(REJECTED, "Tool requires a separate decision");
                }
                if (repetitions != null && repetitions.matches(request, calls, run.history)) {
                    return run.stop(NO_PROGRESS, "Repeated tool call without progress");
                }
                run.budgets.reserve(calls.size());
                var batch = new ToolBatch(turn, request, stop, run.budgets, tools.stopOnFailure());
                var slots = batch.execute(calls, modes);
                var completion = run.merge(turn, request.turn(), slots);
                batch.checkTermination();
                turn.checkVersion(version);
                if (slots.stream().anyMatch(ToolBatch.Slot::terminalViolation)) {
                    return run.stop(RUNTIME_FAILED, "Batch-capable tool returned a terminal result");
                }
                if (tools.stopOnFailure() && run.failure != null) return run.stop(RUNTIME_FAILED, "Tool failed");
                if (run.reference != null) return run.stop(NEEDS_INPUT, "Waiting for host input");
                if (run.conflict && !run.budgets.allowReplan()) return run.stop(CONFLICT, "Tool conflict limit reached");
                if (completion == null) continue;
                // Only evidence selected before this call was actually visible to the model.
                decision = completion;
                run.recordMetadata(decision);
            }
            if (decision instanceof Decision.Ask ask) return run.stop(NEEDS_INPUT, ask.question());
            var resolved = turn.resolveCitations((Decision.Finish) decision);
            checkCancellation(stop);
            if (resolved.isEmpty()) return run.stop(REJECTED, "Invalid completion source");
            var finish = resolved.get();
            boolean accepted = acceptance.test(request, finish);
            checkCancellation(stop);
            if (!accepted) {
                return run.stop(REJECTED, "Completion did not satisfy the host's acceptance criteria");
            }
            long committed = turn.commit(version, finish.changes());
            return new RunResult(COMPLETED, finish.answer(), OptionalLong.of(committed), run.trace, run.history,
                    run.details(finish));
        }
        return run.stop(TURN_LIMIT, "Turn limit reached");
    }

    private Decision askModel(ModelRequest request, TurnBudget budget, RunOutput output) {
        if (client instanceof StreamingModelClient streaming) {
            try (var channel = output.open(request.turn(), StreamDelta.Source.MODEL)) {
                return Objects.requireNonNull(streaming.stream(request, budget, channel));
            }
        }
        return Objects.requireNonNull(client.decide(request, budget));
    }

    private static void checkCancellation(BooleanSupplier stop) {
        if (stop.getAsBoolean()) throw new CancellationException();
    }

    private static final class Execution {
        final List<Observation> history = new ArrayList<>();
        final List<InputTrace> trace = new ArrayList<>();
        final List<Object> metadata = new ArrayList<>();
        String reference;
        Failure failure;
        boolean conflict;
        final RunOutput output;
        final ToolRun budgets;
        private final Consumer<? super RunEvent> observer;
        private final UUID id;
        private final long started;

        Execution(Consumer<? super RunEvent> observer, BooleanSupplier cancelled,
                  Consumer<? super StreamDelta> receiver, ToolRun budgets) {
            this.budgets = Objects.requireNonNull(budgets);
            this.observer = observer;
            id = observer == null && receiver == null ? null : UUID.randomUUID();
            output = new RunOutput(id, cancelled, receiver);
            started = observer == null ? 0 : System.nanoTime();
            if (observer != null) emit(new RunEvent.Started(id));
        }

        void recordMetadata(Decision decision) {
            if (decision.data().metadata() != null) metadata.add(decision.data().metadata());
        }

        Decision.Finish merge(TurnRuntime current, int turn, List<ToolBatch.Slot> slots) {
            Decision.Finish completion = null;
            conflict = false;
            int first = history.size();
            boolean uncertain = false;
            for (var slot : slots) {
                var observation = slot.merge();
                uncertain |= slot.outcome() == ToolOutcome.UNCERTAIN;
                if (failure == null) failure = slot.failure();
                if (observer != null) {
                    emit(new RunEvent.ToolFinished(id, turn, slot.outcome(),
                            Optional.ofNullable(observation).map(Observation::status), slot.elapsed, slot.index));
                }
                if (observation == null) continue;
                history.add(observation);
                conflict |= observation.status() == Observation.Status.CONFLICT;
                if (slot.result != null && !slot.terminalViolation()) {
                    reference = slot.result.pauseReference().orElse(null);
                    completion = slot.result.completion().orElse(null);
                }
            }
            // A lower-index sibling may have stopped because another handler failed.
            if (failure == null && uncertain) failure = new Failure(Source.TOOL_EXECUTION, Optional.empty());
            try {
                for (int i = first; i < history.size(); i++) current.observed(history.get(i));
            } catch (RuntimeException listenerFailure) {
                // A late listener error must not mask an earlier output failure or user cancellation.
                checkCancellation(output);
                throw listenerFailure;
            }
            return completion;
        }

        void finish(RunResult.Status status) {
            if (observer != null) emit(new RunEvent.Finished(id, status, trace.size(), System.nanoTime() - started));
        }

        private void emit(RunEvent event) {
            try {
                observer.accept(event);
            } catch (RuntimeException ignored) {
                // Diagnostics cannot veto actions or replace a completed result.
            }
        }

        RunResult stop(RunResult.Status status, String message) {
            return new RunResult(status, message, OptionalLong.empty(), trace, history, details(null));
        }

        RunResult.Details details(Decision.Finish finish) {
            var value = finish == null ? null : finish.data().value();
            if (value == null && reference == null && failure == null && metadata.isEmpty()
                    && (finish == null || finish.citations().isEmpty())) {
                return RunResult.Details.EMPTY;
            }
            return new RunResult.Details(value, reference, metadata, failure,
                    finish == null ? List.of() : finish.citations());
        }
    }
}
