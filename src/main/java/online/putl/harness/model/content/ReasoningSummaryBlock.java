package online.putl.harness.model.content;

import java.util.Objects;

/** A summary explicitly supplied for display, separate from the answer text. */
public record ReasoningSummaryBlock(String summary) implements AssistantBlock {
    public ReasoningSummaryBlock { Objects.requireNonNull(summary); }

    @Override public String toString() { return "ReasoningSummaryBlock[redacted]"; }
}
