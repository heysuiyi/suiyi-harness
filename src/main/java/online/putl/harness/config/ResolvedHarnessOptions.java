package online.putl.harness.config;

import java.util.Objects;

/** Effective limits and policies for a reusable harness. Contains no mutable run state. */
public record ResolvedHarnessOptions(Runtime runtime, Tools tools, Context context, Observation observation) {
    public ResolvedHarnessOptions {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(observation, "observation");
    }

    public record Runtime(int maxTurns, int maxConflictReplans) {
        public Runtime {
            RuntimeOptions.checkTurns(maxTurns);
            RuntimeOptions.checkReplans(maxConflictReplans);
        }
    }

    public record Tools(int maxCallsPerTurn, int maxToolCalls, int maxConcurrency, ToolFailurePolicy failurePolicy) {
        public Tools {
            ToolOptions.checkPerTurn(maxCallsPerTurn);
            ToolOptions.checkTotal(maxToolCalls);
            ToolOptions.checkConcurrency(maxConcurrency);
            Objects.requireNonNull(failurePolicy, "tools.failurePolicy");
        }
    }

    public record Context(int maxContextUnits) {
        public Context {
            ContextOptions.checkUnits(maxContextUnits);
        }
    }

    public record Observation(TraceLevel traceLevel) {
        public Observation {
            Objects.requireNonNull(traceLevel, "observation.traceLevel");
        }
    }
}
