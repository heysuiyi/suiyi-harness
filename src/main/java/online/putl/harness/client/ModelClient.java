package online.putl.harness.client;

/** Implement with a gateway adapter. Each request is self-contained. */
@FunctionalInterface
public interface ModelClient {
    Decision decide(ModelRequest request);

    /** Override to project this decision's remaining budget into the host protocol. */
    default Decision decide(ModelRequest request, TurnBudget budget) {
        return decide(request);
    }
}
