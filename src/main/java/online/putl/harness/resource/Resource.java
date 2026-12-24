package online.putl.harness.resource;

import java.util.Objects;

/** Authorized description of a business object, independent of session component registration. */
public record Resource(ResourceRef ref, ResourceDescriptor descriptor) {
    public Resource {
        Objects.requireNonNull(ref);
        Objects.requireNonNull(descriptor);
    }
}
