package online.putl.harness.config;

import java.util.Objects;
import java.util.OptionalInt;

/** Selection budget in UTF-16 units, independent of the model's protocol window. */
public record ContextOptions(OptionalInt maxContextUnits) {
    public ContextOptions {
        Objects.requireNonNull(maxContextUnits, "context.maxContextUnits").ifPresent(ContextOptions::checkUnits);
    }

    static void checkUnits(int value) {
        if (value < 1) throw new IllegalArgumentException("context.maxContextUnits must be positive");
    }

    public static final class Builder {
        private OptionalInt units = OptionalInt.empty();

        Builder() {}

        public Builder maxContextUnits(int units) {
            checkUnits(units);
            this.units = OptionalInt.of(units);
            return this;
        }

        ContextOptions build() { return new ContextOptions(units); }
    }
}
