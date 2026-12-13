package online.putl.harness.core;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Compare complete exchanges, independent of how much history the current request can show. */
record RepetitionGuard(int sameResults, Set<String> tools) {
    RepetitionGuard {
        if (sameResults < 2) throw new IllegalArgumentException("Need at least two results to compare");
        tools = Set.copyOf(tools);
    }

    /** Keep just the latest immutable input, isolated from observations and other runs. */
    final class Tracker {
        private Object previous;
        private int consecutive;

        boolean matches(ModelRequest request, Decision.Use use, List<Observation> history) {
            var call = use.call();
            if (!tools.contains(call.name())) {
                previous = null;
                consecutive = 0;
                return false;
            }
            var input = use.data().value();
            consecutive = Objects.equals(input, previous) ? consecutive + 1 : 1;
            previous = input;
            return consecutive > sameResults && matchesHistory(request, call, history);
        }
    }

    private boolean matchesHistory(ModelRequest request, Tool.Call next, List<Observation> history) {
        if (history.size() < sameResults
                || request.tools().stream().noneMatch(s -> s.name().equals(next.name()))) return false;
        var last = history.get(history.size() - 1);
        for (int i = history.size() - 1; i >= history.size() - sameResults; i--) {
            var prior = history.get(i);
            if (prior.status() != Observation.Status.SUCCESS || prior.version() != request.context().version()
                    || !prior.call().name().equals(next.name()) || !prior.call().arguments().equals(next.arguments())
                    || !prior.evidence().equals(last.evidence()) || !prior.text().equals(last.text())) return false;
        }
        return true;
    }
}
