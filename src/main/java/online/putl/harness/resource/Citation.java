package online.putl.harness.resource;

import java.util.Objects;

/** Verified location of a successful tool observation selected for the final decision. */
public record Citation(ResourceRef ref, String tool) {
    public Citation {
        Objects.requireNonNull(ref);
        if (tool.isBlank()) throw new IllegalArgumentException("Missing source tool");
    }
}
