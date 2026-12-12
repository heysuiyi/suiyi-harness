package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.observability.InputTrace;
import online.putl.harness.runtime.observation.Observation;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

import static online.putl.harness.core.RunResult.Status.*;

/** A synchronous loop. Every run owns its history, call ids and input trace. */
public final class AgentLoop {
    private final TurnRuntime runtime;
    private final ModelClient client;

    private final BiPredicate<ModelRequest, Decision.Finish> acceptance;

    public AgentLoop(TurnRuntime runtime, ModelClient client) {
        this(runtime, client, (request, proposal) -> true);
    }

    private AgentLoop(TurnRuntime runtime, ModelClient client, BiPredicate<ModelRequest, Decision.Finish> acceptance) {
        this.acceptance = acceptance;
        this.runtime = Objects.requireNonNull(runtime);
        this.client = Objects.requireNonNull(client);
    }

    /** Add a host-side completion check before any workspace writes. */
    public AgentLoop requiring(BiPredicate<ModelRequest, Decision.Finish> check) {
        return new AgentLoop(runtime, client, acceptance.and(check));
    }

    public RunResult run(String task, int maxTurns) {
        return run(task, maxTurns, () -> false);
    }

    /** Each turn consumes at most one client decision and one tool invocation. No automatic retries. */
    public RunResult run(String task, int maxTurns, BooleanSupplier cancelled) {
        if (task.isBlank() || maxTurns < 1) throw new IllegalArgumentException("Invalid task or turn limit");
        Objects.requireNonNull(cancelled);
        var run = new Execution();
        BooleanSupplier stop = () -> Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
        try {
            while (run.trace.size() < maxTurns) {
                checkCancellation(stop);
                var request = runtime.prepare(task, run.trace.size() + 1, maxTurns, List.copyOf(run.history), stop);
                long version = request.context().version();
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
                    return run.stop(MODEL_FAILED, "Model request failed");
                }
                checkCancellation(stop);
                runtime.checkVersion(version);
                if (decision instanceof Decision.Use use) {
                    if (!run.ids.add(use.call().id())) {
                        return run.stop(DUPLICATE_CALL, "Call id already used");
                    }
                    run.history.add(runtime.execute(request, use.call()));
                    checkCancellation(stop);
                    runtime.checkVersion(version);
                } else if (decision instanceof Decision.Ask ask) {
                    return run.stop(NEEDS_INPUT, ask.question());
                } else if (decision instanceof Decision.Finish finish) {
                    if (!acceptance.test(request, finish)) {
                        return run.stop(REJECTED, "Completion did not satisfy the host's acceptance criteria");
                    }
                    checkCancellation(stop);
                    long committed = runtime.commit(version, finish.changes());
                    return new RunResult(COMPLETED, finish.answer(), OptionalLong.of(committed), run.trace, run.history);
                }
            }
            return run.stop(TURN_LIMIT, "Turn limit reached");
        } catch (ContextAssembler.BudgetExceeded limit) {
            return run.stop(CONTEXT_LIMIT, limit.getMessage());
        } catch (ConcurrentModificationException conflict) {
            return run.stop(CONFLICT, "Workspace changed during the run");
        } catch (SecurityException denied) {
            return run.stop(DENIED, "Action denied");
        } catch (CancellationException cancelledRun) {
            return run.stop(CANCELLED, "Run cancelled");
        } catch (RuntimeException failure) {
            // Preserve completed exchanges even if a later environment refresh or host callback fails.
            return run.stop(RUNTIME_FAILED, "Runtime operation failed");
        }
    }

    private static void checkCancellation(BooleanSupplier stop) {
        if (stop.getAsBoolean()) throw new CancellationException();
    }

    private static final class Execution {
        final List<Observation> history = new ArrayList<>();
        final Set<String> ids = new HashSet<>();
        final List<InputTrace> trace = new ArrayList<>();

        RunResult stop(RunResult.Status status, String message) {
            return new RunResult(status, message, OptionalLong.empty(), trace, history);
        }
    }
}
