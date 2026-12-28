package online.putl.harness.core;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.observation.Observation;

import java.util.List;
import java.util.Set;

/** Compare complete exchanges, independent of how much history the current request can show. */
record RepetitionGuard(int sameResults, Set<String> tools) {
    RepetitionGuard {
        if (sameResults < 2) throw new IllegalArgumentException("Need at least two results to compare");
        tools = Set.copyOf(tools);
    }

    /** Keep just the latest immutable input, isolated from observations and other runs. */
    final class Tracker {
        private List<Object> previous;
        private int consecutive;

        boolean matches(ModelRequest request, List<Decision.Use> calls, List<Observation> history) {
            for (var use : calls) {
                if (!tools.contains(use.call().name())
                        || request.tools().stream().noneMatch(spec -> spec.name().equals(use.call().name()))) {
                    previous = null;
                    consecutive = 0;
                    return false;
                }
            }
            var inputs = calls.stream().map(use -> use.data().value()).toList();
            consecutive = inputs.equals(previous) ? consecutive + 1 : 1;
            previous = inputs;
            if (consecutive <= sameResults) return false;
            int width = calls.size();
            for (int round = 1; round <= sameResults; round++) {
                for (int index = 0; index < width; index++) {
                    var prior = history.get(history.size() - round * width + index);
                    var last = history.get(history.size() - width + index);
                    var call = calls.get(index).call();
                    if (prior.turn() != request.turn() - round || prior.status() != Observation.Status.SUCCESS
                            || prior.version() != request.context().version()
                            || !prior.call().name().equals(call.name()) || !prior.call().arguments().equals(call.arguments())
                            || !prior.evidence().equals(last.evidence()) || !prior.text().equals(last.text())) return false;
                }
            }
            return true;
        }
    }
}
