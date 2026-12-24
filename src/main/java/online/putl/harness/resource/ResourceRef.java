package online.putl.harness.resource;

import java.util.Objects;
import java.util.Optional;

/** A locator, never an authorization grant. Revisions are compared only within one identity. */
public record ResourceRef(String workspaceId, ResourceId id, Optional<String> revision, Optional<Selector> selector) {
    public ResourceRef {
        if (workspaceId.isBlank() || revision.map(String::isBlank).orElse(false)) {
            throw new IllegalArgumentException("Empty workspace or revision");
        }
        Objects.requireNonNull(id);
        Objects.requireNonNull(selector);
    }

    public ResourceRef(String workspaceId, ResourceId id) {
        this(workspaceId, id, Optional.empty(), Optional.empty());
    }
}
