package online.putl.harness.config;

import java.util.Objects;
import java.util.Optional;

/** Settings for host diagnostics. Listeners are attached to the harness separately. */
public record ObservationOptions(Optional<TraceLevel> traceLevel) {
    public ObservationOptions {
        Objects.requireNonNull(traceLevel, "observation.traceLevel");
    }

    public static final class Builder {
        private Optional<TraceLevel> level = Optional.empty();

        Builder() {}

        public Builder traceLevel(TraceLevel level) {
            this.level = Optional.of(Objects.requireNonNull(level, "observation.traceLevel"));
            return this;
        }

        ObservationOptions build() { return new ObservationOptions(level); }
    }
}
