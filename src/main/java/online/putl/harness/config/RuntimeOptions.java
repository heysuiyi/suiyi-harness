package online.putl.harness.config;

import java.util.Objects;
import java.util.OptionalInt;

/** Explicit per-run limits, shared across all stages. */
public record RuntimeOptions(OptionalInt maxTurns, OptionalInt maxConflictReplans) {
    public RuntimeOptions {
        Objects.requireNonNull(maxTurns, "runtime.maxTurns").ifPresent(RuntimeOptions::checkTurns);
        Objects.requireNonNull(maxConflictReplans, "runtime.maxConflictReplans").ifPresent(RuntimeOptions::checkReplans);
    }

    static void checkTurns(int value) {
        if (value < 1) throw new IllegalArgumentException("runtime.maxTurns must be positive");
    }

    static void checkReplans(int value) {
        if (value < 0) throw new IllegalArgumentException("runtime.maxConflictReplans must be non-negative");
    }

    public static final class Builder {
        private OptionalInt turns = OptionalInt.empty();
        private OptionalInt replans = OptionalInt.empty();

        Builder() {}

        public Builder maxTurns(int count) {
            checkTurns(count);
            turns = OptionalInt.of(count);
            return this;
        }

        public Builder maxConflictReplans(int count) {
            checkReplans(count);
            replans = OptionalInt.of(count);
            return this;
        }

        RuntimeOptions build() { return new RuntimeOptions(turns, replans); }
    }
}
