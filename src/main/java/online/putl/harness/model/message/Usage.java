package online.putl.harness.model.message;

import java.util.OptionalLong;

/** Provider-reported counts. Missing measurements are distinct from reported zeroes. */
public record Usage(OptionalLong inputTokens, OptionalLong outputTokens, OptionalLong cacheReadTokens,
                    OptionalLong cacheWriteTokens, OptionalLong reasoningTokens) {
    private static final OptionalLong MISSING = OptionalLong.empty();
    private static final Usage UNKNOWN = new Usage(MISSING, MISSING, MISSING, MISSING, MISSING);

    public Usage {
        if (inputTokens.orElse(0) < 0 || outputTokens.orElse(0) < 0 || cacheReadTokens.orElse(0) < 0
                || cacheWriteTokens.orElse(0) < 0 || reasoningTokens.orElse(0) < 0) {
            throw new IllegalArgumentException("Negative token count");
        }
    }

    public static Usage unknown() { return UNKNOWN; }

    public static Usage of(long inputTokens, long outputTokens) {
        return new Usage(OptionalLong.of(inputTokens), OptionalLong.of(outputTokens), MISSING, MISSING, MISSING);
    }
}
