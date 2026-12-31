package online.putl.harness.config;

import java.util.OptionalInt;

/** Selection budget in UTF-16 units, independent of the model's protocol window. */
public record ContextOptions(OptionalInt maxContextUnits) {
    public ContextOptions { Limit.UNITS.check(maxContextUnits); }

    public static final class Builder {
        private OptionalInt units = OptionalInt.empty();

        Builder() {}

        public Builder maxContextUnits(int n) { units = Limit.UNITS.of(n); return this; }

        ContextOptions build() { return new ContextOptions(units); }
    }
}
