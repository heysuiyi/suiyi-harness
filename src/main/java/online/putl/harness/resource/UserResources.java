package online.putl.harness.resource;

import java.util.Optional;

/** Host UI access. Opening, browsing and resolving objects require no session or model call. */
public interface UserResources {
    Optional<Resource> resolve(ResourceRef ref);
    ResourcePage discover(String provider, ResourceQuery query);
}
