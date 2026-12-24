package online.putl.harness.resource;

/** Optional search or listing. Apply access rules before pagination and scope any cursor to the caller. */
public interface Discoverable extends ResourceProvider {
    ResourcePage discover(ResourceAccess access, ResourceQuery query);
}
