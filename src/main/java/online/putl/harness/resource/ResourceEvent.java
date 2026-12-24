package online.putl.harness.resource;

import java.util.List;
import java.util.Objects;

/** Private session event. Recheck display access before forwarding to a user. */
public record ResourceEvent(Kind kind, String callId, List<ResourceRef> refs) {
    public enum Kind { DISCOVERED, OBSERVED }

    public ResourceEvent {
        Objects.requireNonNull(kind);
        if (callId.isBlank()) throw new IllegalArgumentException("Missing call id");
        refs = List.copyOf(refs);
    }
}
