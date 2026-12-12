package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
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

import static online.putl.harness.core.RunResult.Status.*;

/** A synchronous loop. Every run owns its history, call ids and input trace. */
public final class AgentLoop {
    private final TurnRuntime runtime;
    private final ModelClient client;
    private final BiPredicate<ModelRequest, Decision.Finish> acceptance;
    private final Consumer<? super RunEvent> observer;
    private final Predicate<ModelRequest> authorized;
    private final RepetitionGuard repetitions;

    public AgentLoop(TurnRuntime runtime, ModelClient client) {
        this(runtime, client, (request, proposal) -> true, null, request -> true, null);
    }

    private AgentLoop(TurnRuntime runtime, ModelClient client, BiPredicate<ModelRequest, Decision.Finish> acceptance,
                      Consumer<? super RunEvent> observer, Predicate<ModelRequest> authorized,
                      RepetitionGuard repetitions) {
        this.acceptance = acceptance;
        this.observer = observer;
        this.authorized = authorized;
        this.repetitions = repetitions;
        this.runtime = Objects.requireNonNull(runtime);
        this.client = Objects.requireNonNull(client);
    }

    /** Add a host-side completion check before any workspace writes. */
    public AgentLoop requiring(BiPredicate<ModelRequest, Decision.Finish> check) {
        return new AgentLoop(runtime, client, acceptance.and(check), observer, authorized, repetitions);
    }

    /** Require permission to send the assembled request, including any selected tool history. */
    public AgentLoop authorizingRequests(Predicate<ModelRequest> check) {
        return new AgentLoop(runtime, client, acceptance, observer, authorized.and(check), repetitions);
    }

    /** Stop before repeating a deterministic read after consecutive identical successes. */
    public AgentLoop stoppingOnRepetition(int sameResults, Set<String> tools) {
        return new AgentLoop(runtime, client, acceptance, observer, authorized, new RepetitionGuard(sameResults, tools));
    }

    /** Return a loop with a synchronous diagnostic listener. Replaces any prior listener. */
    public AgentLoop observing(Consumer<? super RunEvent> listener) {
        return new AgentLoop(runtime, client, acceptance, Objects.requireNonNull(listener), authorized, repetitions);
    }

    public RunResult run(String task, int maxTurns) {
        return run(task, maxTurns, () -> false);
    }

    /** Each turn consumes at most one client decision and one tool invocation. No automatic retries. */
    public RunResult run(String task, int maxTurns, BooleanSupplier cancelled) {
        if (task.isBlank() || maxTurns < 1) throw new IllegalArgumentException("Invalid task or turn limit");
        Objects.requireNonNull(cancelled);
        var run = new Execution(observer);
        var result = runChecked(run, task, maxTurns, cancelled);
        run.finish(result.status());
        return result;
    }

    private RunResult runChecked(Execution run, String task, int maxTurns, BooleanSupplier cancelled) {
        BooleanSupplier stop = () -> Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
        try {
            return ActionLoop.run(maxTurns, run.history,
                    turn -> decide(run, task, maxTurns, stop, turn),
                    observation -> {
                        checkCancellation(stop);
                        runtime.checkVersion(observation.version());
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
            return run.stop(CANCELLED, "Run cancelled");
        } catch (RuntimeException failure) {
            // Preserve completed exchanges even if a later environment refresh or host callback fails.
            return run.stop(RUNTIME_FAILED, "Runtime operation failed");
        }
    }

    private ActionLoop.Step<Observation, RunResult> decide(Execution run, String task, int maxTurns,
                                                            BooleanSupplier stop, ActionLoop.Turn<Observation> turn) {
        checkCancellation(stop);
        var request = runtime.prepare(task, turn.number(), maxTurns, turn.observations(), stop);
        long version = request.context().version();
        checkCancellation(stop);
        if (!authorized.test(request)) {
            return ActionLoop.finish(run.stop(DENIED, "Model request denied"));
        }
        runtime.checkVersion(version);
        checkCancellation(stop);
        run.trace.add(InputTrace.from(request));
        Decision decision;
        try {
            decision = Objects.requireNonNull(client.decide(request));
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (RuntimeException clientError) {
            checkCancellation(stop);
            return ActionLoop.finish(run.stop(MODEL_FAILED, "Model request failed"));
        }
        checkCancellation(stop);
        runtime.checkVersion(version);
        if (decision instanceof Decision.Use use) {
            return ActionLoop.invoke(use.call().id(), () -> {
                // The kernel checks call IDs first. A stopped call never reaches the dispatch observer.
                if (repetitions != null && repetitions.matches(request, use.call(), run.history)) {
                    throw new NoProgress();
                }
                return run.execute(runtime, request, use.call());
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
        long committed = runtime.commit(version, finish.changes());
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
        private final Consumer<? super RunEvent> observer;
        private final UUID id;
        private final long started;

        Execution(Consumer<? super RunEvent> observer) {
            this.observer = observer;
            id = observer == null ? null : UUID.randomUUID();
            started = observer == null ? 0 : System.nanoTime();
            if (observer != null) emit(new RunEvent.Started(id));
        }

        Observation execute(TurnRuntime runtime, ModelRequest request, Tool.Call call) {
            if (observer == null) return runtime.execute(request, call);
            var attempt = new Tool.Attempt();
            long before = System.nanoTime();
            Observation result = null;
            try {
                result = runtime.execute(request, call, attempt);
                return result;
            } finally {
                var status = result == null ? null : result.status();
                var outcome = attempt.started() ? ToolOutcome.UNCERTAIN : ToolOutcome.NOT_STARTED;
                if (status == Observation.Status.SUCCESS) outcome = ToolOutcome.RETURNED;
                emit(new RunEvent.ToolFinished(id, request.turn(), outcome,
                        Optional.ofNullable(status), System.nanoTime() - before));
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
