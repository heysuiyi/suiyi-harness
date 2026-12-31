package online.putl.harness;

import online.putl.harness.runtime.observation.TextEvidence;

import java.util.*;

/** Per-actor metadata only. A newer version replaces all older ranges of that resource. */
public final class ReadHistory {
    /** Maximal intervals have strictly increasing ends. Never stitch distinct observations together. */
    static final class Ranges {
        private final TreeMap<Integer, Integer> ends = new TreeMap<>();

        boolean covers(int start, int end) {
            var previous = ends.floorEntry(start);
            return previous != null && previous.getValue() >= end;
        }

        boolean add(TextEvidence span) {
            if (covers(span.start(), span.end())) return false;
            var later = ends.tailMap(span.start(), true);
            while (!later.isEmpty() && later.firstEntry().getValue() <= span.end()) later.pollFirstEntry();
            ends.put(span.start(), span.end());
            return true;
        }
    }

    private record Reads(String version, Map<String, Ranges> byRepresentation) {}

    private final Map<String, Reads> resources = new HashMap<>();
    private TextEvidence latest;

    ReadHistory() {}

    void record(TextEvidence span) {
        var reads = resources.get(span.resource());
        if (reads == null || !reads.version.equals(span.version())) {
            reads = new Reads(span.version(), new HashMap<>());
            resources.put(span.resource(), reads);
        }
        reads.byRepresentation.computeIfAbsent(span.representation(), ignored -> new Ranges()).add(span);
        latest = span;
    }

    /** Last verified span in observation order, without the underlying text. */
    public Optional<TextEvidence> latest() { return Optional.ofNullable(latest); }

    /** Require a single verified read covering the full requested interval. */
    public boolean covers(String resource, String version, String representation, int start, int end) {
        var reads = resources.get(resource);
        if (start < 0 || end <= start || reads == null || !reads.version.equals(version)) return false;
        var ranges = reads.byRepresentation.get(representation);
        return ranges != null && ranges.covers(start, end);
    }

    void clear() {
        resources.clear();
        latest = null;
    }
}
