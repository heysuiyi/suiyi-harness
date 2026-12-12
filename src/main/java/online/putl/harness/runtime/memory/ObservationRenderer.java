package online.putl.harness.runtime.memory;

import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.Observation.Output;
import online.putl.harness.runtime.observation.Observation.Status;
import online.putl.harness.runtime.observation.TextEvidence;

import java.util.ArrayList;
import java.util.List;

/** Select the text shown to the model, without changing the identity or status of an exchange. */
@FunctionalInterface
public interface ObservationRenderer {
    /** Age is one for the most recent tool result. */
    String render(Observation result, int age);

    /** An arbitrary rewrite cannot establish which parts of the source are still visible. */
    default Output project(Observation result, int age) {
        String text = render(result, age);
        return new Output(text, result.text().equals(text) ? result.evidence() : List.of());
    }

    static ObservationRenderer full() {
        return (result, age) -> result.text();
    }

    /**
     * Preserve the start and end of large text outputs. Limits count Unicode code points
     * of original text, excluding the omission marker. The final context budget still applies.
     */
    static ObservationRenderer excerpt(int latestLimit, int olderLimit) {
        if (latestLimit < 2 || olderLimit < 2) throw new IllegalArgumentException("Need room for both ends");
        return new ObservationRenderer() {
            public String render(Observation result, int age) {
                return project(result, age).text();
            }

            public Output project(Observation result, int age) {
                String text = result.text();
                int limit = age == 1 ? latestLimit : olderLimit;
                if (result.status() != Status.SUCCESS || text.length() <= limit) {
                    return new Output(text, result.evidence());
                }
                int size = text.codePointCount(0, text.length());
                if (size <= limit) return new Output(text, result.evidence());
                int head = text.offsetByCodePoints(0, limit / 2);
                int tail = text.offsetByCodePoints(text.length(), -(limit - limit / 2));
                String marker = "\n[… " + (size - limit) + " code points omitted …]\n";
                var visible = new ArrayList<TextEvidence>();
                retain(visible, result, 0, head, 0);
                retain(visible, result, tail, text.length(), head + marker.length());
                return new Output(text.substring(0, head) + marker + text.substring(tail), visible);
            }
        };
    }

    private static void retain(List<TextEvidence> visible, Observation result, int from, int to, int destination) {
        for (var span : result.evidence()) {
            int start = Math.max(span.offset(), from);
            int end = Math.min(span.offset() + (span.end() - span.start()), to);
            if (start >= end) continue;
            visible.add(new TextEvidence(span.resource(), span.version(), span.representation(),
                    span.start() + (start - span.offset()), span.start() + (end - span.offset()),
                    destination + (start - from)));
        }
    }
}
