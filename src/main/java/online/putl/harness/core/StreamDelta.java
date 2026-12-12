package online.putl.harness.core;

import java.util.UUID;

/** Private, provisional output for the caller of runStreaming. Never an instruction or a receipt. */
public record StreamDelta(UUID runId, int turn, Source source, String text) {
    public enum Source { MODEL, TOOL }

    @Override
    public String toString() {
        return "StreamDelta[runId=" + runId + ", turn=" + turn + ", source=" + source + "]";
    }
}
