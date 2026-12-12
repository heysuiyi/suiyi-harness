package online.putl.harness.core;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;

import java.util.List;
import java.util.function.BiPredicate;

/** Reusable host checks for AgentLoop.requiring. */
public final class CompletionChecks {
    private CompletionChecks() {}

    /** Require one visible span in the final request to cover the specified UTF-16 interval. */
    public static BiPredicate<ModelRequest, Decision.Finish> shows(String tool, String resource, String version,
                                                                  String representation, int start, int end) {
        if (tool.isBlank() || resource.isBlank() || version.isBlank() || representation.isBlank()
                || start < 0 || start >= end) throw new IllegalArgumentException("Invalid required evidence");
        return (request, finish) -> request.observations().stream()
                .filter(o -> tool.equals(o.call().name()))
                .flatMap(o -> o.evidence().stream())
                .anyMatch(span -> resource.equals(span.resource()) && version.equals(span.version())
                        && representation.equals(span.representation()) && span.start() <= start && span.end() >= end);
    }

    /** Each named artifact must have a nonblank value in this proposal, even if already present. */
    public static BiPredicate<ModelRequest, Decision.Finish> publishes(String... keys) {
        var required = List.of(keys);
        if (required.isEmpty() || required.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("Expected nonblank artifact keys");
        }
        return (request, finish) -> required.stream()
                .allMatch(key -> !finish.changes().getOrDefault(key, "").isBlank());
    }
}
