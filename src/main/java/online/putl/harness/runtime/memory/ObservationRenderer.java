package online.putl.harness.runtime.memory;

import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.Observation.Status;

/** Select the text shown to the model, without changing the identity or status of an exchange. */
@FunctionalInterface
public interface ObservationRenderer {
    /** Age is one for the most recent tool result. */
    String render(Observation result, int age);

    static ObservationRenderer full() {
        return (result, age) -> result.text();
    }

    /**
     * Preserve the start and end of large text outputs. Limits count Unicode code points
     * of original text, excluding the omission marker. The final context budget still applies.
     */
    static ObservationRenderer excerpt(int latestLimit, int olderLimit) {
        if (latestLimit < 2 || olderLimit < 2) throw new IllegalArgumentException("Need room for both ends");
        return (result, age) -> {
            String text = result.text();
            if (result.status() != Status.SUCCESS) return text;
            int limit = age == 1 ? latestLimit : olderLimit;
            int size = text.codePointCount(0, text.length());
            if (size <= limit) return text;
            int start = text.offsetByCodePoints(0, limit / 2);
            int end = text.offsetByCodePoints(text.length(), -(limit - limit / 2));
            return text.substring(0, start) + "\n[… " + (size - limit) + " code points omitted …]\n"
                    + text.substring(end);
        };
    }
}
