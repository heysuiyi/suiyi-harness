package online.putl.harness.client;

import java.util.function.Consumer;

/** Trusted host logic for typed commands, artifacts and workflow decisions. */
@FunctionalInterface
public interface DecisionSource {
    Decision decide(TurnRequest request);

    /** Override to project this decision's remaining budget into the host protocol. */
    default Decision decide(TurnRequest request, TurnBudget budget) {
        return decide(request);
    }

    default Decision decide(TurnRequest request, TurnBudget budget, Consumer<String> progress) {
        return decide(request, budget);
    }
}
