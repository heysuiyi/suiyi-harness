package online.putl.harness.core;

import online.putl.harness.client.*;
import online.putl.harness.runtime.observation.Observation;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Per-stage decision protocol. Generation closes its output channel before the journal is advanced. */
interface TurnDriver {
    interface Factory {
        TurnDriver create(RunCall run, StageJournal journal, List<Observation> history, int contextBudget);
    }

    sealed interface Response permits Proposed, Stopped {}
    record Proposed(Decision decision) implements Response {}
    record Stopped(RunResult.Status status, String message) implements Response {}

    boolean usesModel();
    TurnRequest prepare(TurnRequest turn, TurnBudget limits);
    /** Only optional protocol metadata can be dropped before the first model invocation. */
    default Optional<TurnRequest> withoutDeclaration(TurnRequest request) { return Optional.empty(); }
    default void beforeGeneration(String task, boolean first) {}
    Supplier<Response> generate(TurnRequest turn, TurnBudget budget, Consumer<String> text);
    void observed(List<Observation> batch, PausedTurn position);
    default boolean continueAfter(Decision.Finish finish) { return false; }
}
