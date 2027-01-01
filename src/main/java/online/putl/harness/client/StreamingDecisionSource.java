package online.putl.harness.client;

import java.util.function.Consumer;

/** A gateway may publish user-visible text while producing one authoritative decision. */
@FunctionalInterface
public interface StreamingDecisionSource extends DecisionSource {
    /**
     * Emit deltas in order and wait for the protocol's terminal response before returning.
     * On truncation or failure throw instead of constructing a decision from a partial response.
     * Close upstream resources on every exit, including cancellation from the receiver.
     */
    Decision stream(TurnRequest request, Consumer<String> onText);

    /** Receives the snapshot used by the outbound request estimator. */
    default Decision stream(TurnRequest request, TurnBudget budget, Consumer<String> onText) {
        return stream(request, onText);
    }

    @Override
    default Decision decide(TurnRequest request, TurnBudget budget, Consumer<String> progress) {
        return stream(request, budget, progress);
    }

    @Override
    default Decision decide(TurnRequest request, TurnBudget budget) {
        return stream(request, budget, ignored -> {});
    }

    /** Ordinary callers only need the complete decision. */
    @Override
    default Decision decide(TurnRequest request) {
        return stream(request, ignored -> {});
    }
}
