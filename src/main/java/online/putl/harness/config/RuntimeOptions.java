package online.putl.harness.config;

import java.util.OptionalInt;

/** Explicit per-run limits, shared across all stages. */
public record RuntimeOptions(OptionalInt maxTurns, OptionalInt maxConflictReplans) {
    public RuntimeOptions {
        Limit.TURNS.check(maxTurns);
        Limit.REPLANS.check(maxConflictReplans);
    }

    public static final class Builder {
        private OptionalInt turns = OptionalInt.empty();
        private OptionalInt replans = OptionalInt.empty();

        Builder() {}

        public Builder maxTurns(int n) { turns = Limit.TURNS.of(n); return this; }
        public Builder maxConflictReplans(int n) { replans = Limit.REPLANS.of(n); return this; }

        RuntimeOptions build() { return new RuntimeOptions(turns, replans); }
    }
}
