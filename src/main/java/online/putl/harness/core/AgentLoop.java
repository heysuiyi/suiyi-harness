package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.*;
import online.putl.harness.core.RunResult.Failure;
import online.putl.harness.core.RunResult.Failure.Source;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.message.AssistantMessage;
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

/** One turn loop for both model messages and trusted host decisions. All execution state is stage-local. */
public final class AgentLoop {
    private record RequestChecks(Predicate<TurnRequest> authorized, BiPredicate<TurnRequest, TurnBudget> fits) {
        static final RequestChecks NONE = new RequestChecks(r -> true, (r, budget) -> true);
    }

    private record Driver(ModelClient model, DecisionSource host) {}
    private record ToolPolicy(RepetitionGuard repetitions, boolean stopOnFailure) {}

    private final Supplier<? extends TurnRuntime> runtime;
    private final Driver driver;
    private final BiPredicate<TurnRequest, Decision.Finish> acceptance;
    private final Consumer<? super RunEvent> observer;
    private final RequestChecks requests;
    private final ToolPolicy tools;

    public AgentLoop(Supplier<? extends TurnRuntime> runtime, DecisionSource host) {
        this(runtime, new Driver(null, Objects.requireNonNull(host)));
    }

    public AgentLoop(Supplier<? extends TurnRuntime> runtime, ModelClient model) {
        this(runtime, new Driver(Objects.requireNonNull(model), null));
    }

    private AgentLoop(Supplier<? extends TurnRuntime> runtime, Driver driver) {
        this(runtime, driver, (request, proposal) -> true, null, RequestChecks.NONE, new ToolPolicy(null, false));
    }

    private AgentLoop(Supplier<? extends TurnRuntime> runtime, Driver driver,
                      BiPredicate<TurnRequest, Decision.Finish> acceptance,
                      Consumer<? super RunEvent> observer, RequestChecks requests,
                      ToolPolicy tools) {
        this.acceptance = acceptance;
        this.observer = observer;
        this.requests = requests;
        this.tools = tools;
        this.runtime = Objects.requireNonNull(runtime);
        this.driver = driver;
    }

    /** Add a host-side completion check before any workspace writes. */
    public AgentLoop requiring(BiPredicate<TurnRequest, Decision.Finish> check) {
        return new AgentLoop(runtime, driver, acceptance.and(check), observer, requests, tools);
    }

    /** Require permission to send the assembled request, including any selected tool history. */
    public AgentLoop authorizingRequests(Predicate<TurnRequest> check) {
        var checks = new RequestChecks(requests.authorized().and(check), requests.fits());
        return new AgentLoop(runtime, driver, acceptance, observer, checks, tools);
    }

    /** Estimate the whole protocol input once per check. The output reservation uses the same units. */
    public AgentLoop withRequestBudget(long window, long reservedOutput, ToLongFunction<TurnRequest> estimate) {
        Objects.requireNonNull(estimate);
        return withRequestBudgetForTurn(window, reservedOutput, (request, budget) -> estimate.applyAsLong(request));
    }

    /** Estimate using the same request and remaining limits as the model client. */
    public AgentLoop withRequestBudgetForTurn(long window, long reservedOutput,
                                              ToLongBiFunction<TurnRequest, TurnBudget> estimate) {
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
        return new AgentLoop(runtime, driver, acceptance, observer, checks, tools);
    }

    /** Stop before repeating a deterministic read after consecutive identical successes. */
    public AgentLoop stoppingOnRepetition(int sameResults, Set<String> tools) {
        return new AgentLoop(runtime, driver, acceptance, observer, requests,
                new ToolPolicy(new RepetitionGuard(sameResults, tools), this.tools.stopOnFailure()));
    }

    /** Stop on an authorization or handler exception instead of asking the model to recover. */
    public AgentLoop stoppingOnToolFailure() {
        return new AgentLoop(runtime, driver, acceptance, observer, requests,
                new ToolPolicy(tools.repetitions(), true));
    }

    /** Return a loop with a synchronous diagnostic listener. Replaces any prior listener. */
    public AgentLoop observing(Consumer<? super RunEvent> listener) {
        return new AgentLoop(runtime, driver, acceptance, Objects.requireNonNull(listener), requests, tools);
    }

    public RunCall run(String task, int maxTurns) { return run(task, maxTurns, () -> false); }

    public RunCall run(String task, int maxTurns, BooleanSupplier cancelled) {
        if (task.isBlank() || maxTurns < 1) throw new IllegalArgumentException("Invalid task or turn limit");
        Objects.requireNonNull(cancelled);
        return new RunCall(call -> {
            try (var run = new ToolRun(new ToolRun.Limits(1, maxTurns, 1, 1))) {
                return runStage(task, maxTurns, cancelled, null, run, call,
                        new StageJournal(List.of(), Set.of(), null, (messages, position) -> {}), Integer.MAX_VALUE);
            }
        });
    }

    public RunResult runStage(String task, int maxTurns, BooleanSupplier cancelled,
                              Consumer<? super StreamDelta> receiver, ToolRun budgets,
                              RunCall call, StageJournal journal, int contextBudget) {
        var run = new Execution(cancelled, receiver, budgets, call, journal, contextBudget, maxTurns);
        try (run.output) {
            var result = run.checked(task);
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
        private final RunCall call;
        private final ToolRun budgets;
        private final UUID id;
        private final long started;
        private final ModelTurns model;
        private final StageJournal journal;
        private final int maxTurns;

        Execution(BooleanSupplier cancelled, Consumer<? super StreamDelta> receiver, ToolRun budgets,
                  RunCall call, StageJournal journal, int contextBudget, int maxTurns) {
            this.call = call;
            this.maxTurns = maxTurns;
            this.journal = journal;
            this.budgets = Objects.requireNonNull(budgets);
            if (journal.resumed != null) {
                var paused = journal.resumed;
                if (paused.model() != (driver.model != null)) throw new IllegalStateException("Decision source changed");
                budgets.restore(paused);
                history.addAll(paused.history());
                history.forEach(item -> seen.add(item.call().id()));
            }
            model = driver.model == null ? null : new ModelTurns(driver.model, call, journal, history, contextBudget);
            id = UUID.randomUUID();
            output = new RunOutput(id, () -> call.cancelled() || cancelled.getAsBoolean(), delta -> {
                call.progress(delta);
                if (receiver != null) receiver.accept(delta);
            });
            started = observer == null ? 0 : System.nanoTime();
            if (observer != null) emit(new RunEvent.Started(id));
        }

        RunResult checked(String task) {
            try {
                return decide(task);
            } catch (ContextAssembler.BudgetExceeded limit) {
                return stop(CONTEXT_LIMIT, limit.getMessage());
            } catch (ConcurrentModificationException conflict) {
                return stop(CONFLICT, "Workspace or required input changed");
            } catch (SecurityException denied) {
                return stop(DENIED, "Action denied");
            } catch (CancellationException cancelledRun) {
                if (output.failed() || call.listenerFailed()) {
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

        private RunResult decide(String task) {
            int completed = journal.resumed == null ? 0 : journal.resumed.turn();
            if (journal.results.stream().anyMatch(o -> o.status() == Observation.Status.CONFLICT)
                    && !budgets.allowReplan()) return stop(CONFLICT, "Tool conflict limit reached");
            if (tools.stopOnFailure() && journal.results.stream().anyMatch(o -> o.status() == Observation.Status.FAILED)) {
                return stop(RUNTIME_FAILED, "Tool failed");
            }
            for (int i = completed; i < maxTurns; i++) {
                output.check();
                var turn = runtime.get();
                var request = turn.prepare(task, i + 1, maxTurns, List.copyOf(history), output, budgets.hint());
                var budget = budgets.snapshot(maxTurns - i);
                if (model != null) request = model.prepare(request, budget);
                long version = request.context().version();
                turn.checkVersion(version);
                output.check();
                boolean authorized = requests.authorized().test(request);
                output.check();
                if (!authorized) return stop(DENIED, "Model request denied");
                boolean fits = requests.fits().test(request, budget);
                turn.checkVersion(version);
                output.check();
                if (!fits) return stop(CONTEXT_LIMIT, "Model request exceeds the available window");

                trace.add(InputTrace.from(request));
                if (model != null && i == 0) model.start(task);
                var result = model == null ? askHost(turn, request, budget) : askModel(turn, request);
                if (result != null) return result;
            }
            return stop(TURN_LIMIT, "Turn limit reached");
        }

        private RunResult askModel(TurnRuntime turn, TurnRequest request) {
            AssistantMessage reply;
            try (var channel = output.openModel(request.turn())) {
                reply = model.generate(request, channel);
            } catch (RuntimeException error) {
                return modelFailure(error);
            }
            model.received(request.turn(), reply);
            output.check();
            turn.checkVersion(request.context().version());
            return switch (reply.stopReason()) {
                case STOP -> complete(turn, request, new Decision.Finish(reply.text()));
                case LENGTH -> stop(TRUNCATED, "Model response truncated");
                case ABORTED -> stop(CANCELLED, "Model generation aborted");
                case ERROR -> modelFailure(null);
                case TOOL_USE -> {
                    List<Decision.Use> calls;
                    try {
                        calls = model.tools(reply);
                    } catch (IllegalArgumentException invalid) {
                        yield stop(REJECTED, "Invalid tool request");
                    }
                    yield dispatch(turn, request, calls);
                }
            };
        }

        private RunResult askHost(TurnRuntime turn, TurnRequest request, TurnBudget budget) {
            Decision decision;
            try (var channel = output.openModel(request.turn())) {
                decision = Objects.requireNonNull(driver.host.decide(request, budget, channel));
            } catch (RuntimeException error) {
                return modelFailure(error);
            }
            recordMetadata(decision);
            output.check();
            turn.checkVersion(request.context().version());
            journal.persist.accept(List.of(), null);
            if (decision instanceof Decision.Ask ask) return stop(NEEDS_INPUT, ask.question());
            if (decision instanceof Decision.Finish finish) return complete(turn, request, finish);
            var calls = decision instanceof Decision.Use one ? List.of(one) : ((Decision.Batch) decision).calls();
            return dispatch(turn, request, calls);
        }

        private RunResult modelFailure(RuntimeException error) {
            if (error instanceof CancellationException cancelled) throw cancelled;
            output.check();
            failure = new Failure(Source.MODEL, Optional.ofNullable(error));
            return stop(MODEL_FAILED, "Model request failed");
        }

        /** A non-terminal batch leaves its observations in history for the next decision. */
        private RunResult dispatch(TurnRuntime turn, TurnRequest request, List<Decision.Use> calls) {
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
            var completion = merge(turn, request.turn(), slots, batch.reference != null);
            batch.checkTermination();
            turn.checkVersion(request.context().version());
            if (batch.terminal == REJECTED) return stop(REJECTED, "Submit operations separately");
            if (batch.terminal == DENIED) return stop(DENIED, "Host handoff unavailable");
            if (slots.stream().anyMatch(ToolBatch.Slot::terminalViolation)) {
                return stop(RUNTIME_FAILED, "Batch-capable tool returned a terminal result");
            }
            if (tools.stopOnFailure() && failure != null) return stop(RUNTIME_FAILED, "Tool failed");
            if (batch.reference != null) {
                journal.pending = new PausedTurn(request.turn(), maxTurns,
                        budgets.remaining(), budgets.replans(), request.context().version(), model != null,
                        history, calls.stream().map(Decision.Use::call).toList());
            }
            if (reference != null) return stop(NEEDS_INPUT, "Waiting for host input");
            if (conflict && !budgets.allowReplan()) return stop(CONFLICT, "Tool conflict limit reached");
            if (completion == null) return null;
            recordMetadata(completion);
            return complete(turn, request, completion);
        }

        /** A terminal tool result may only cite evidence visible before its dispatch. */
        private RunResult complete(TurnRuntime turn, TurnRequest request, Decision.Finish proposed) {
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

        private void recordMetadata(Decision decision) {
            if (decision.data().metadata() != null) metadata.add(decision.data().metadata());
        }

        private Decision.Finish merge(TurnRuntime current, int turn, List<ToolBatch.Slot> slots, boolean deferred) {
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
            // Hold sparse preflight denials until the host settles the entire batch in request order.
            if (!deferred) {
                var batch = history.subList(first, history.size());
                // After a successful follow-up batch, retry inference only from its new tail.
                PausedTurn next = null;
                if (journal.resumed != null && !uncertain && reference == null && completion == null
                        && batch.size() == slots.size()) {
                    next = new PausedTurn(turn, maxTurns, budgets.remaining(), budgets.replans(),
                            batch.get(0).version(), model != null, history, List.of());
                }
                if (model != null) model.observed(batch, next);
                else if (next != null) journal.persist.accept(List.of(), next);
            }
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
