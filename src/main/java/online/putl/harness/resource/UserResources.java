package online.putl.harness.resource;

import java.util.Optional;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Host UI access. Opening, browsing and resolving objects require no session or model call. */
public interface UserResources {
    Optional<Resource> resolve(ResourceRef ref);
    default Map<ResourceRef, Resource> resolveAll(List<ResourceRef> refs) {
        var result = new LinkedHashMap<ResourceRef, Resource>();
        refs.stream().distinct().forEach(ref -> resolve(ref).ifPresent(value -> result.put(ref, value)));
        return java.util.Collections.unmodifiableMap(result);
    }
    ResourcePage discover(String provider, ResourceQuery query);
}
