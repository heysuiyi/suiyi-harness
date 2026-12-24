package online.putl.harness.resource;

import java.util.Optional;

/** Shared by sessions of one handle. Implementations must support concurrent access. */
@FunctionalInterface
public interface ResourceProvider {
    /** Hide inaccessible objects as empty. Never silently change a version or widen a selection. */
    Optional<Resource> resolve(ResourceAccess access, ResourceRef ref);
}
