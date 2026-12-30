package online.putl.harness.config;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/** Explicit tool limits. An omitted total follows the final turn limit. */
public record ToolOptions(OptionalInt maxCallsPerTurn, OptionalInt maxToolCalls, OptionalInt maxConcurrency,
                          Optional<ToolFailurePolicy> failurePolicy) {
    public ToolOptions {
        Objects.requireNonNull(maxCallsPerTurn, "tools.maxCallsPerTurn").ifPresent(ToolOptions::checkPerTurn);
        Objects.requireNonNull(maxToolCalls, "tools.maxToolCalls").ifPresent(ToolOptions::checkTotal);
        Objects.requireNonNull(maxConcurrency, "tools.maxConcurrency").ifPresent(ToolOptions::checkConcurrency);
        Objects.requireNonNull(failurePolicy, "tools.failurePolicy");
    }

    static void checkPerTurn(int value) {
        if (value < 1) throw new IllegalArgumentException("tools.maxCallsPerTurn must be positive");
    }

    static void checkTotal(int value) {
        if (value < 1) throw new IllegalArgumentException("tools.maxToolCalls must be positive");
    }

    static void checkConcurrency(int value) {
        if (value < 1) throw new IllegalArgumentException("tools.maxConcurrency must be positive");
    }

    public static final class Builder {
        private OptionalInt perTurn = OptionalInt.empty();
        private OptionalInt total = OptionalInt.empty();
        private OptionalInt concurrency = OptionalInt.empty();
        private Optional<ToolFailurePolicy> policy = Optional.empty();

        Builder() {}

        public Builder maxCallsPerTurn(int count) {
            checkPerTurn(count);
            perTurn = OptionalInt.of(count);
            return this;
        }

        public Builder maxToolCalls(int count) {
            checkTotal(count);
            total = OptionalInt.of(count);
            return this;
        }

        public Builder maxConcurrency(int count) {
            checkConcurrency(count);
            concurrency = OptionalInt.of(count);
            return this;
        }

        public Builder failurePolicy(ToolFailurePolicy policy) {
            this.policy = Optional.of(Objects.requireNonNull(policy, "tools.failurePolicy"));
            return this;
        }

        ToolOptions build() { return new ToolOptions(perTurn, total, concurrency, policy); }
    }
}
