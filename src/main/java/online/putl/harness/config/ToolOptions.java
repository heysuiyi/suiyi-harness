package online.putl.harness.config;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/** Explicit tool limits. An omitted total follows the final turn limit. */
public record ToolOptions(OptionalInt maxCallsPerTurn, OptionalInt maxToolCalls, OptionalInt maxConcurrency,
                          Optional<ToolFailurePolicy> failurePolicy) {
    public ToolOptions {
        Limit.PER_TURN.check(maxCallsPerTurn);
        Limit.TOTAL.check(maxToolCalls);
        Limit.CONCURRENCY.check(maxConcurrency);
        Objects.requireNonNull(failurePolicy, "tools.failurePolicy");
    }

    public static final class Builder {
        private OptionalInt perTurn = OptionalInt.empty();
        private OptionalInt total = OptionalInt.empty();
        private OptionalInt concurrency = OptionalInt.empty();
        private Optional<ToolFailurePolicy> policy = Optional.empty();

        Builder() {}

        public Builder maxCallsPerTurn(int n) { perTurn = Limit.PER_TURN.of(n); return this; }
        public Builder maxToolCalls(int n) { total = Limit.TOTAL.of(n); return this; }
        public Builder maxConcurrency(int n) { concurrency = Limit.CONCURRENCY.of(n); return this; }
        public Builder failurePolicy(ToolFailurePolicy policy) {
            this.policy = Optional.of(Objects.requireNonNull(policy, "tools.failurePolicy"));
            return this;
        }

        ToolOptions build() { return new ToolOptions(perTurn, total, concurrency, policy); }
    }
}
