package online.putl.harness.core;

import java.util.UUID;
import java.util.OptionalInt;

/** Private, provisional output for the caller of runStreaming. Never an instruction or a receipt. */
public record StreamDelta(UUID runId, int turn, Source source, String text, OptionalInt index) {
    public enum Source { MODEL, TOOL }

    public StreamDelta(UUID runId, int turn, Source source, String text) {
        this(runId, turn, source, text, source == Source.MODEL ? OptionalInt.empty() : OptionalInt.of(0));
    }

    public StreamDelta {
        if (index.isPresent() != (source == Source.TOOL) || index.orElse(0) < 0) {
            throw new IllegalArgumentException("Invalid call position");
        }
    }

    @Override
    public String toString() {
        return "StreamDelta[runId=" + runId + ", turn=" + turn + ", source=" + source + ", index=" + index + "]";
    }
}
