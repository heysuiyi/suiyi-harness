package online.putl.harness.core;

import online.putl.harness.runtime.tool.ExecutionMode;

import java.util.List;

import static online.putl.harness.runtime.tool.ExecutionMode.PARALLEL;

/** A parallel group has at least two adjacent members. All other positions are serial barriers. */
final class ToolScheduler {
    static boolean parallel(List<ExecutionMode> modes, int i) {
        return modes.get(i) == PARALLEL && (i > 0 && modes.get(i - 1) == PARALLEL
                || i + 1 < modes.size() && modes.get(i + 1) == PARALLEL);
    }
}
