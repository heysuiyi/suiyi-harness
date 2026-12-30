package online.putl.harness.client;

/**
 * Snapshot before this model decision. Remaining turns include the current decision.
 * Tool calls are shared across stages and may be exhausted while turns remain.
 * The per-turn allowance is the smaller of the positive configured cap and the remaining calls.
 */
public record TurnBudget(int remainingTurns, int remainingToolCalls, int maxCallsThisTurn) {
    public TurnBudget {
        if (remainingTurns < 1) throw new IllegalArgumentException("remainingTurns must be positive");
        if (remainingToolCalls < 0) throw new IllegalArgumentException("remainingToolCalls must be non-negative");
        if (maxCallsThisTurn < 0 || maxCallsThisTurn > remainingToolCalls) {
            throw new IllegalArgumentException("maxCallsThisTurn must be between zero and remainingToolCalls");
        }
        if (remainingToolCalls > 0 && maxCallsThisTurn == 0) {
            throw new IllegalArgumentException("maxCallsThisTurn must be positive while tool calls remain");
        }
    }
}
