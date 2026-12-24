package online.putl.harness.resource;

import online.putl.harness.Role;

import java.util.Optional;

/** Host-side scope of a single access. A role is present on every agent path. */
public interface ResourceAccess {
    enum Purpose { DISCOVER, DESCRIBE, USE, SEND, CITE }

    String workspaceId();
    <T> T scope(Class<T> type);
    Optional<Role> role();
    Purpose purpose();
}
