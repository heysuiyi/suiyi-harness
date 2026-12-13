package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.observability.InputTrace;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.observability.RunEvent.ToolOutcome;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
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
import java.util.function.ToLongFunction;

import static online.putl.harness.core.RunResult.Status.*;

/** A synchronous loop. Every run owns its history, call ids and input trace. */
public final class AgentLoop {
    private record RequestChecks(Predicate<ModelRequest> authorized, Predicate<ModelRequest> fits) {
        static final RequestChecks NONE = new RequestChecks(r -> true, r -> true);
    }

    private final TurnRuntime runtime;
    private final ModelClient client;
    private final BiPredicate<ModelRequest, Decision.Finish> acceptance;
    private final Consumer<? super RunEvent> observer;
    private final RequestChecks requests;
    private final RepetitionGuard repetitions;

    public AgentLoop(TurnRuntime runtime, ModelClient client) {
        this(runtime, client, (request, proposal) -> true, null, RequestChecks.NONE, null);
    }

    private AgentLoop(TurnRuntime runtime, ModelClient client, BiPredicate<ModelRequest, Decision.Finish> acceptance,
                      Consumer<? super RunEvent> observer, RequestChecks requests,
                      RepetitionGuard repetitions) {
        this.acceptance = acceptance;
        this.observer = observer;
        this.requests = requests;
        this.repetitions = repetitions;
        this.runtime = Objects.requireNonNull(runtime);
        this.client = Objects.requireNonNull(client);
    }

    /** Add a host-side completion check before any workspace writes. */
    public AgentLoop requiring(BiPredicate<ModelRequest, Decision.Finish> check) {
        return new AgentLoop(runtime, client, acceptance.and(check), observer, requests, repetitions);
    }

    /** Require permission to send the assembled request, including any selected tool history. */
    public AgentLoop authorizingRequests(Predicate<ModelRequest> check) {
        var checks = new RequestChecks(requests.authorized().and(check), requests.fits());
        return new AgentLoop(runtime, client, acceptance, observer, checks, repetitions);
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
        return new AgentLoop(runtime, client, acceptance, observer, checks, repetitions);
    }

    /** Stop before repeating a deterministic read after consecutive identical successes. */
    public AgentLoop stoppingOnRepetition(int sameResults, Set<String> tools) {
        return new AgentLoop(runtime, client, acceptance, observer, requests, new RepetitionGuard(sameResults, tools));
    }

    /** Return a loop with a synchronous diagnostic listener. Replaces any prior listener. */
    public AgentLoop observing(Consumer<? super RunEvent> listener) {
        return new AgentLoop(runtime, client, acceptance, Objects.requireNonNull(listener), requests, repetitions);
    }

    public RunResult run(String task, int maxTurns) {
        return run(task, maxTurns, () -> false);
    }

    /** Each turn consumes at most one client decision and one tool invocation. No automatic retries. */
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
        if (task.isBlank() || maxTurns < 1) throw new IllegalArgumentException("Invalid task or turn limit");
        Objects.requireNonNull(cancelled);
        var run = new Execution(observer, cancelled, receiver);
        try (run.output) {
            var result = runChecked(run, task, maxTurns);
            run.finish(result.status());
            return result;
        }
    }

    private RunResult runChecked(Execution run, String task, int maxTurns) {
        BooleanSupplier stop = run.output;
        try {
            return ActionLoop.run(maxTurns, run.history,
                    turn -> decide(run, task, maxTurns, stop, turn),
                    observation -> {
                        run.current.observed(observation);
                        checkCancellation(stop);
                        run.current.checkVersion(observation.version());
                    },
                    (reason, history) -> reason == ActionLoop.Stop.REPEATED_ACTION
                            ? run.stop(DUPLICATE_CALL, "Call id already used")
                            : run.stop(TURN_LIMIT, "Turn limit reached"));
        } catch (NoProgress repeated) {
            return run.stop(NO_PROGRESS, "Repeated tool call without progress");
        } catch (ContextAssembler.BudgetExceeded limit) {
            return run.stop(CONTEXT_LIMIT, limit.getMessage());
        } catch (ConcurrentModificationException conflict) {
            return run.stop(CONFLICT, "Workspace or required input changed");
        } catch (SecurityException denied) {
            return run.stop(DENIED, "Action denied");
        } catch (CancellationException cancelledRun) {
            if (run.output.failed()) return run.stop(RUNTIME_FAILED, "Output delivery failed");
            return run.stop(CANCELLED, "Run cancelled");
        } catch (RuntimeException failure) {
            // Preserve completed exchanges even if a later environment refresh or host callback fails.
            return run.stop(RUNTIME_FAILED, "Runtime operation failed");
        }
    }

    private ActionLoop.Step<Observation, RunResult> decide(Execution run, String task, int maxTurns,
                                                            BooleanSupplier stop, ActionLoop.Turn<Observation> turn) {
        checkCancellation(stop);
        run.current = runtime.forTurn();
        var request = run.current.prepare(task, turn.number(), maxTurns, turn.observations(), stop);
        long version = request.context().version();
        run.current.checkVersion(version);
        checkCancellation(stop);
        if (requests != RequestChecks.NONE) {
            if (!requests.authorized().test(request)) {
                return ActionLoop.finish(run.stop(DENIED, "Model request denied"));
            }
            checkCancellation(stop);
            boolean fits = requests.fits().test(request);
            run.current.checkVersion(version);
            checkCancellation(stop);
            if (!fits) return ActionLoop.finish(run.stop(CONTEXT_LIMIT, "Model request exceeds the available window"));
        }
        run.trace.add(InputTrace.from(request));
        Decision decision;
        try {
            if (client instanceof StreamingModelClient streaming) {
                try (var channel = run.output.open(request.turn(), StreamDelta.Source.MODEL)) {
                    decision = Objects.requireNonNull(streaming.stream(request, channel));
                }
            } else {
                decision = Objects.requireNonNull(client.decide(request));
            }
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (RuntimeException clientError) {
            checkCancellation(stop);
            return ActionLoop.finish(run.stop(MODEL_FAILED, "Model request failed"));
        }
        checkCancellation(stop);
        run.current.checkVersion(version);
        if (decision instanceof Decision.Use use) {
            return ActionLoop.invoke(use.call().id(), () -> {
                // The kernel checks call IDs first. A stopped call never reaches the dispatch observer.
                if (repetitions != null && repetitions.matches(request, use.call(), run.history)) {
                    throw new NoProgress();
                }
                return run.execute(request, use.call());
            });
        }
        if (decision instanceof Decision.Ask ask) {
            return ActionLoop.finish(run.stop(NEEDS_INPUT, ask.question()));
        }
        var finish = (Decision.Finish) decision;
        if (!acceptance.test(request, finish)) {
            return ActionLoop.finish(run.stop(REJECTED, "Completion did not satisfy the host's acceptance criteria"));
        }
        checkCancellation(stop);
        long committed = run.current.commit(version, finish.changes());
        return ActionLoop.finish(new RunResult(COMPLETED, finish.answer(), OptionalLong.of(committed),
                run.trace, run.history));
    }

    private static void checkCancellation(BooleanSupplier stop) {
        if (stop.getAsBoolean()) throw new CancellationException();
    }

    private static final class NoProgress extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class Execution {
        final List<Observation> history = new ArrayList<>();
        final List<InputTrace> trace = new ArrayList<>();
        final RunOutput output;
        TurnRuntime current;
        private final Consumer<? super RunEvent> observer;
        private final UUID id;
        private final long started;

        Execution(Consumer<? super RunEvent> observer, BooleanSupplier cancelled,
                  Consumer<? super StreamDelta> receiver) {
            this.observer = observer;
            id = observer == null && receiver == null ? null : UUID.randomUUID();
            output = new RunOutput(id, cancelled, receiver);
            started = observer == null ? 0 : System.nanoTime();
            if (observer != null) emit(new RunEvent.Started(id));
        }

        Observation execute(ModelRequest request, Tool.Call call) {
            if (observer == null && !output.enabled()) return current.execute(request, call);
            var channel = output.enabled() ? output.open(request.turn(), StreamDelta.Source.TOOL) : null;
            var attempt = channel == null ? new Tool.Attempt() : new Tool.Attempt(channel);
            long before = observer == null ? 0 : System.nanoTime();
            Observation result = null;
            try (channel; attempt) {
                result = current.execute(request, call, attempt);
                return result;
            } finally {
                if (observer != null) {
                    var status = result == null ? null : result.status();
                    var outcome = attempt.started() ? ToolOutcome.UNCERTAIN : ToolOutcome.NOT_STARTED;
                    if (status == Observation.Status.SUCCESS) outcome = ToolOutcome.RETURNED;
                    emit(new RunEvent.ToolFinished(id, request.turn(), outcome,
                            Optional.ofNullable(status), System.nanoTime() - before));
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
            return new RunResult(status, message, OptionalLong.empty(), trace, history);
        }
    }
}
