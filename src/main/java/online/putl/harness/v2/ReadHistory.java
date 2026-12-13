package online.putl.harness.v2;

import online.putl.harness.runtime.observation.TextEvidence;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Per-actor metadata only. A newer version replaces all older ranges of that resource. */
public final class ReadHistory {
    private record Range(String representation, int start, int end) {}
    private record Reads(String version, Set<Range> ranges) {}

    private final Map<String, Reads> resources = new HashMap<>();
    private TextEvidence latest;

    ReadHistory() {}

    void record(TextEvidence span) {
        var reads = resources.get(span.resource());
        if (reads == null || !reads.version().equals(span.version())) {
            reads = new Reads(span.version(), new HashSet<>());
            resources.put(span.resource(), reads);
        }
        reads.ranges().add(new Range(span.representation(), span.start(), span.end()));
        latest = span;
    }

    /** Last verified span in observation order, without the underlying text. */
    public Optional<TextEvidence> latest() { return Optional.ofNullable(latest); }

    /** Require a single verified read covering the full requested interval. */
    public boolean covers(String resource, String version, String representation, int start, int end) {
        var reads = resources.get(resource);
        return start >= 0 && end > start && reads != null && reads.version().equals(version)
                && reads.ranges().stream().anyMatch(r -> r.representation().equals(representation)
                && r.start() <= start && r.end() >= end);
    }

    void clear() {
        resources.clear();
        latest = null;
    }
}
