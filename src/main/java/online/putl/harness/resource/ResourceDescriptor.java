package online.putl.harness.resource;

import java.util.Objects;

/** Display data safe for the requesting actor. No raw entity or trusted instruction. */
public record ResourceDescriptor(String type, String name, String description) {
    public ResourceDescriptor {
        if (type.isBlank() || name.isBlank()) throw new IllegalArgumentException("Empty resource type or name");
        Objects.requireNonNull(description);
    }
}
