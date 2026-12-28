package online.putl.harness.core;

import online.putl.harness.runtime.tool.ExecutionMode;

import java.util.ArrayList;
import java.util.List;

/** Pure positional plan. Non-parallel calls are barriers on both sides. */
final class ToolScheduler {
    record Group(int start, int end, int capacity) {}

    static List<Group> plan(List<ExecutionMode> modes, int concurrency) {
        var groups = new ArrayList<Group>();
        for (int start = 0; start < modes.size();) {
            int end = start + 1;
            if (modes.get(start) == ExecutionMode.PARALLEL) {
                while (end < modes.size() && modes.get(end) == ExecutionMode.PARALLEL) end++;
            }
            groups.add(new Group(start, end, Math.min(end - start, concurrency)));
            start = end;
        }
        return List.copyOf(groups);
    }
}
