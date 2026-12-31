package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.*;
import online.putl.harness.core.RunResult.Failure;
import online.putl.harness.core.RunResult.Failure.Source;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.observability.InputTrace;
import online.putl.harness.observability.RunEvent.ToolOutcome;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.*;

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

    public RunResult run(String task, int maxTurns) { return run(task, maxTurns, () -> false); }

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
        var run = new Execution(cancelled, receiver, budgets);
        try (run.output) {
            var result = run.checked(task, maxTurns);
            run.finish(result.status());
            return result;
        }
    }

    private final class Execution {
        private final Set<String> seen = new HashSet<>();
        private final RepetitionGuard.Tracker repetitions =
                tools.repetitions == null ? null : tools.repetitions.new Tracker();
        private final List<Observation> history = new ArrayList<>();
        private final List<InputTrace> trace = new ArrayList<>();
        private final List<Object> metadata = new ArrayList<>();
        private String reference;
        private Failure failure;
        private boolean conflict;
        private final RunOutput output;
        private final ToolRun budgets;
        private final UUID id;
        private final long started;

        Execution(BooleanSupplier cancelled, Consumer<? super StreamDelta> receiver, ToolRun budgets) {
            this.budgets = Objects.requireNonNull(budgets);
            id = observer == null && receiver == null ? null : UUID.randomUUID();
            output = new RunOutput(id, cancelled, receiver);
            started = observer == null ? 0 : System.nanoTime();
            if (observer != null) emit(new RunEvent.Started(id));
        }

        RunResult checked(String task, int maxTurns) {
            try {
                return decide(task, maxTurns);
            } catch (ContextAssembler.BudgetExceeded limit) {
                return stop(CONTEXT_LIMIT, limit.getMessage());
            } catch (ConcurrentModificationException conflict) {
                return stop(CONFLICT, "Workspace or required input changed");
            } catch (SecurityException denied) {
                return stop(DENIED, "Action denied");
            } catch (CancellationException cancelledRun) {
                if (output.failed()) {
                    failure = new Failure(Source.OUTPUT, Optional.empty());
                    return stop(RUNTIME_FAILED, "Output delivery failed");
                }
                return stop(CANCELLED, "Run cancelled");
            } catch (RuntimeException error) {
                // Preserve completed exchanges even if a later environment refresh or host callback fails.
                failure = new Failure(Source.RUNTIME, Optional.of(error));
                return stop(RUNTIME_FAILED, "Runtime operation failed");
            }
        }

        private RunResult decide(String task, int maxTurns) {
            for (int i = 0; i < maxTurns; i++) {
                output.check();
                var turn = runtime.get();
                var request = turn.prepare(task, i + 1, maxTurns, List.copyOf(history), output, budgets.hint());
                long version = request.context().version();
                turn.checkVersion(version);
                output.check();
                boolean authorized = requests.authorized().test(request);
                output.check();
                if (!authorized) return stop(DENIED, "Model request denied");
                var budget = budgets.snapshot(maxTurns - i);
                boolean fits = requests.fits().test(request, budget);
                turn.checkVersion(version);
                output.check();
                if (!fits) return stop(CONTEXT_LIMIT, "Model request exceeds the available window");

                trace.add(InputTrace.from(request));
                Decision decision;
                try {
                    decision = askModel(request, budget);
                } catch (CancellationException cancelledCall) {
                    throw cancelledCall;
                } catch (RuntimeException clientError) {
                    output.check();
                    failure = new Failure(Source.MODEL, Optional.of(clientError));
                    return stop(MODEL_FAILED, "Model request failed");
                }
                recordMetadata(decision);
                output.check();
                turn.checkVersion(version);
                if (decision instanceof Decision.Ask ask) return stop(NEEDS_INPUT, ask.question());
                if (decision instanceof Decision.Finish finish) return complete(turn, request, finish);

                var result = dispatch(turn, request, decision);
                if (result != null) return result;
            }
            return stop(TURN_LIMIT, "Turn limit reached");
        }

        /** A non-terminal batch leaves its observations in history for the next decision. */
        private RunResult dispatch(TurnRuntime turn, ModelRequest request, Decision decision) {
            var calls = decision instanceof Decision.Use one ? List.of(one) : ((Decision.Batch) decision).calls();
            for (var use : calls) {
                if (!seen.add(use.call().id())) return stop(DUPLICATE_CALL, "Call id already used");
            }
            if (calls.size() > budgets.available()) return stop(TOOL_LIMIT, "Tool call limit reached");
            var visible = new HashMap<String, Tool.Spec>();
            request.tools().forEach(t -> visible.put(t.name(), t));
            var modes = calls.stream().map(use -> visible.containsKey(use.call().name())
                    ? turn.mode(use.call().name()) : ExecutionMode.SERIAL).toList();
            if (calls.size() > 1 && modes.contains(ExecutionMode.SINGLE)) {
                return stop(REJECTED, "Tool requires a separate decision");
            }
            if (repetitions != null && repetitions.matches(request, calls, history, visible.keySet())) {
                return stop(NO_PROGRESS, "Repeated tool call without progress");
            }
            budgets.reserve(calls.size());
            var batch = new ToolBatch(turn, request, output, budgets, tools.stopOnFailure());
            var slots = batch.execute(calls, modes, Collections.unmodifiableMap(visible));
            if (batch.reference != null) reference = batch.reference;
            var completion = merge(turn, request.turn(), slots);
            batch.checkTermination();
            turn.checkVersion(request.context().version());
            if (batch.terminal == REJECTED) return stop(REJECTED, "Submit operations separately");
            if (batch.terminal == DENIED) return stop(DENIED, "Host handoff unavailable");
            if (slots.stream().anyMatch(ToolBatch.Slot::terminalViolation)) {
                return stop(RUNTIME_FAILED, "Batch-capable tool returned a terminal result");
            }
            if (tools.stopOnFailure() && failure != null) return stop(RUNTIME_FAILED, "Tool failed");
            if (reference != null) return stop(NEEDS_INPUT, "Waiting for host input");
            if (conflict && !budgets.allowReplan()) return stop(CONFLICT, "Tool conflict limit reached");
            if (completion == null) return null;
            recordMetadata(completion);
            return complete(turn, request, completion);
        }

        /** A terminal tool result may only cite evidence visible before its dispatch. */
        private RunResult complete(TurnRuntime turn, ModelRequest request, Decision.Finish proposed) {
            var resolved = turn.resolveCitations(proposed);
            output.check();
            if (resolved.isEmpty()) return stop(REJECTED, "Invalid completion source");
            var finish = resolved.get();
            boolean accepted = acceptance.test(request, finish);
            output.check();
            if (!accepted) return stop(REJECTED, "Completion did not satisfy the host's acceptance criteria");
            long committed = turn.commit(request.context().version(), finish.changes());
            return new RunResult(COMPLETED, finish.answer(), OptionalLong.of(committed), trace, history,
                    details(finish));
        }

        private Decision askModel(ModelRequest request, TurnBudget budget) {
            if (client instanceof StreamingModelClient streaming) {
                try (var channel = output.openModel(request.turn())) {
                    return Objects.requireNonNull(streaming.stream(request, budget, channel));
                }
            }
            return Objects.requireNonNull(client.decide(request, budget));
        }

        private void recordMetadata(Decision decision) {
            if (decision.data().metadata() != null) metadata.add(decision.data().metadata());
        }

        private Decision.Finish merge(TurnRuntime current, int turn, List<ToolBatch.Slot> slots) {
            Decision.Finish completion = null;
            conflict = false;
            int first = history.size();
            boolean uncertain = false;
            for (var slot : slots) {
                var observation = slot.merge();
                var outcome = slot.outcome();
                uncertain |= outcome == ToolOutcome.UNCERTAIN;
                if (failure == null) failure = slot.failure();
                if (observer != null) {
                    emit(new RunEvent.ToolFinished(id, turn, outcome,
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
                output.check();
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

        private RunResult stop(RunResult.Status status, String message) {
            return new RunResult(status, message, OptionalLong.empty(), trace, history, details(null));
        }

        private RunResult.Details details(Decision.Finish finish) {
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
