package online.putl.harness.core;

import online.putl.harness.client.*;
import online.putl.harness.runtime.observation.Observation;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Deterministic workflows use the same tool executor, approval checkpoint and budget as model calls. */
record HostTurnDriver(DecisionSource source, StageJournal journal) implements TurnDriver {
    @Override public boolean usesModel() { return false; }
    @Override public TurnRequest prepare(TurnRequest turn, TurnBudget limits) { return turn; }

    @Override public Supplier<Response> generate(TurnRequest turn, TurnBudget budget, Consumer<String> text) {
        var decision = Objects.requireNonNull(source.decide(turn, budget, text));
        return () -> {
            journal.persist.accept(List.of(), null);
            return new Proposed(decision);
        };
    }

    @Override public void observed(List<Observation> batch, PausedTurn position) {
        if (position != null) journal.persist.accept(List.of(), position);
    }
}
