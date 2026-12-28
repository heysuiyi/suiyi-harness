package online.putl.harness.resource;

import java.util.Optional;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Shared by sessions of one handle. Implementations must support concurrent access. */
@FunctionalInterface
public interface ResourceProvider {
    /** Hide inaccessible objects as empty. Never silently change a version or widen a selection. */
    Optional<Resource> resolve(ResourceAccess access, ResourceRef ref);

    /** One authorization checkpoint. Key by the original request, even when pinning a revision. */
    default Map<ResourceRef, Resource> resolveAll(ResourceAccess access, List<ResourceRef> refs) {
        var found = new LinkedHashMap<ResourceRef, Resource>();
        for (var ref : refs) resolve(access, ref).ifPresent(value -> found.put(ref, value));
        return Map.copyOf(found);
    }
}
