package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.core.RunResult.Failure;
import online.putl.harness.core.RunResult.Failure.Source;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.observability.InputTrace;
import online.putl.harness.observability.RunEvent.ToolOutcome;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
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
import java.util.function.ToLongFunction;

import static online.putl.harness.core.RunResult.Status.*;

/** A synchronous loop. Every run owns its history, call ids and input trace. */
public final class AgentLoop {
    private record RequestChecks(Predicate<ModelRequest> authorized, Predicate<ModelRequest> fits) {
        static final RequestChecks NONE = new RequestChecks(r -> true, r -> true);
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
        if (window <= 0 || reservedOutput < 0 || reservedOutput > window) {
            throw new IllegalArgumentException("Invalid model window or output reservation");
        }
        Objects.requireNonNull(estimate);
        var fits = requests.fits().and(request -> {
            long input = estimate.applyAsLong(request);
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
        return runStage(task, maxTurns, cancelled, receiver, new ToolRun(new ToolRun.Limits(1, maxTurns, 1)));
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
            boolean fits = requests.fits().test(request);
            turn.checkVersion(version);
            checkCancellation(stop);
            if (!fits) return run.stop(CONTEXT_LIMIT, "Model request exceeds the available window");

            run.trace.add(InputTrace.from(request));
            Decision decision;
            try {
                decision = askModel(request, run.output);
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
                if (calls.size() > 1 && calls.stream().anyMatch(use -> request.tools().stream()
                        .anyMatch(t -> t.name().equals(use.call().name()) && turn.mode(t.name()) == ExecutionMode.SINGLE))) {
                    return run.stop(REJECTED, "Tool requires a separate decision");
                }
                if (repetitions != null && repetitions.matches(request, calls, run.history)) {
                    return run.stop(NO_PROGRESS, "Repeated tool call without progress");
                }
                run.budgets.reserve(calls.size());
                Decision.Finish completion = null;
                boolean conflict = false;
                for (int index = 0; index < calls.size(); index++) {
                    var use = calls.get(index);
                    checkCancellation(stop);
                    var exchange = run.execute(turn, request, use, index);
                    var observation = exchange.observation();
                    conflict |= observation.status() == Observation.Status.CONFLICT;
                    run.history.add(observation);
                    run.reference = exchange.result().flatMap(Tool.Result::pauseReference).orElse(null);
                    turn.observed(observation);
                    checkCancellation(stop);
                    turn.checkVersion(observation.version());
                    if (tools.stopOnFailure() && observation.status() == Observation.Status.FAILED) {
                        return run.stop(RUNTIME_FAILED, "Tool failed");
                    }
                    completion = exchange.result().flatMap(Tool.Result::completion).orElse(null);
                    if (run.reference != null || completion != null) {
                        if (turn.mode(use.call().name()) != ExecutionMode.SINGLE) {
                            return run.stop(RUNTIME_FAILED, "Batch-capable tool returned a terminal result");
                        }
                        if (run.reference != null) return run.stop(NEEDS_INPUT, "Waiting for host input");
                    }
                }
                if (conflict && !run.budgets.allowReplan()) return run.stop(CONFLICT, "Tool conflict limit reached");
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

    private Decision askModel(ModelRequest request, RunOutput output) {
        if (client instanceof StreamingModelClient streaming) {
            try (var channel = output.open(request.turn(), StreamDelta.Source.MODEL)) {
                return Objects.requireNonNull(streaming.stream(request, channel));
            }
        }
        return Objects.requireNonNull(client.decide(request));
    }

    private static void checkCancellation(BooleanSupplier stop) {
        if (stop.getAsBoolean()) throw new CancellationException();
    }

    private record Exchange(Observation observation, Optional<Tool.Result> result) {}

    private static final class Execution {
        final List<Observation> history = new ArrayList<>();
        final List<InputTrace> trace = new ArrayList<>();
        final List<Object> metadata = new ArrayList<>();
        String reference;
        Failure failure;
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

        Exchange execute(TurnRuntime current, ModelRequest request, Decision.Use use, int index) {
            var channel = output.enabled() ? output.openTool(request.turn(), index) : null;
            var attempt = new Tool.Attempt(channel == null ? ignored -> {} : channel, use.data().value());
            long before = observer == null ? 0 : System.nanoTime();
            Observation result = null;
            try (channel; attempt) {
                var dispatch = current.bind(request, use.call(), attempt, output);
                result = dispatch.merge().apply(dispatch.work().get());
                var error = attempt.takeFailure();
                if (result.status() == Observation.Status.FAILED && failure == null) {
                    failure = new Failure(attempt.started() ? Source.TOOL_EXECUTION : Source.TOOL_AUTHORIZATION,
                            error);
                }
                return new Exchange(result, result.status() == Observation.Status.SUCCESS
                        ? attempt.takeResult() : Optional.empty());
            } finally {
                if (result == null && attempt.started()) {
                    failure = new Failure(Source.TOOL_EXECUTION, Optional.empty());
                }
                if (observer != null) {
                    var status = result == null ? null : result.status();
                    var outcome = attempt.started() ? ToolOutcome.UNCERTAIN : ToolOutcome.NOT_STARTED;
                    if (status == Observation.Status.SUCCESS || status == Observation.Status.CONFLICT
                            || status == Observation.Status.DENIED && attempt.started()) outcome = ToolOutcome.RETURNED;
                    emit(new RunEvent.ToolFinished(id, request.turn(), outcome,
                            Optional.ofNullable(status), System.nanoTime() - before, index));
                }
            }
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
