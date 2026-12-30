package online.putl.harness.config;

import java.util.Objects;
import java.util.OptionalInt;
import java.util.function.Consumer;

/** An immutable layer. Unspecified fields neither override earlier values nor freeze defaults. */
public record HarnessOptions(RuntimeOptions runtime, ToolOptions tools, ContextOptions context,
                             ObservationOptions observation) {
    public HarnessOptions {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(observation, "observation");
    }

    public static Builder builder() { return new Builder(); }

    /** Overlay explicit fields only. Zero replans and an explicit CONTINUE are both overrides. */
    public HarnessOptions withOverrides(HarnessOptions overrides) {
        Objects.requireNonNull(overrides, "options");
        return new HarnessOptions(
                new RuntimeOptions(overlay(runtime.maxTurns(), overrides.runtime.maxTurns()),
                        overlay(runtime.maxConflictReplans(), overrides.runtime.maxConflictReplans())),
                new ToolOptions(overlay(tools.maxCallsPerTurn(), overrides.tools.maxCallsPerTurn()),
                        overlay(tools.maxToolCalls(), overrides.tools.maxToolCalls()),
                        overlay(tools.maxConcurrency(), overrides.tools.maxConcurrency()),
                        overrides.tools.failurePolicy().or(tools::failurePolicy)),
                new ContextOptions(overlay(context.maxContextUnits(), overrides.context.maxContextUnits())),
                new ObservationOptions(overrides.observation.traceLevel().or(observation::traceLevel)));
    }

    private static OptionalInt overlay(OptionalInt value, OptionalInt override) {
        return override.isPresent() ? override : value;
    }

    /** Apply defaults only after all layers have been combined. */
    public ResolvedHarnessOptions resolve() {
        int turns = runtime.maxTurns().orElse(16);
        return new ResolvedHarnessOptions(
                new ResolvedHarnessOptions.Runtime(turns, runtime.maxConflictReplans().orElse(1)),
                new ResolvedHarnessOptions.Tools(tools.maxCallsPerTurn().orElse(1), tools.maxToolCalls().orElse(turns),
                        tools.maxConcurrency().orElse(1), tools.failurePolicy().orElse(ToolFailurePolicy.CONTINUE)),
                new ResolvedHarnessOptions.Context(context.maxContextUnits().orElse(65_536)),
                new ResolvedHarnessOptions.Observation(observation.traceLevel().orElse(TraceLevel.TOOLS)));
    }

    public static final class Builder {
        private final RuntimeOptions.Builder runtime = new RuntimeOptions.Builder();
        private final ToolOptions.Builder tools = new ToolOptions.Builder();
        private final ContextOptions.Builder context = new ContextOptions.Builder();
        private final ObservationOptions.Builder observation = new ObservationOptions.Builder();

        private Builder() {}

        public Builder runtime(Consumer<RuntimeOptions.Builder> configure) {
            configure.accept(runtime);
            return this;
        }

        public Builder tools(Consumer<ToolOptions.Builder> configure) {
            configure.accept(tools);
            return this;
        }

        public Builder context(Consumer<ContextOptions.Builder> configure) {
            configure.accept(context);
            return this;
        }

        public Builder observation(Consumer<ObservationOptions.Builder> configure) {
            configure.accept(observation);
            return this;
        }

        public HarnessOptions build() {
            return new HarnessOptions(runtime.build(), tools.build(), context.build(), observation.build());
        }
    }
}
