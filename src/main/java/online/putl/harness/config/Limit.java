package online.putl.harness.config;

import java.util.Objects;
import java.util.OptionalInt;

/** Builders, explicit layers and effective options enforce the same bounds. */
enum Limit {
    TURNS("runtime.maxTurns"), REPLANS("runtime.maxConflictReplans"),
    PER_TURN("tools.maxCallsPerTurn"), TOTAL("tools.maxToolCalls"), CONCURRENCY("tools.maxConcurrency"),
    UNITS("context.maxContextUnits");

    private final String path;

    Limit(String path) { this.path = path; }

    void check(OptionalInt value) { Objects.requireNonNull(value, path).ifPresent(this::check); }

    void check(int value) {
        if (this == REPLANS) {
            if (value < 0) throw new IllegalArgumentException(path + " must be non-negative");
        } else if (value <= 0) throw new IllegalArgumentException(path + " must be positive");
    }

    OptionalInt of(int value) {
        check(value);
        return OptionalInt.of(value);
    }
}
