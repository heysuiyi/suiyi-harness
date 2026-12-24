package online.putl.harness.resource;

import online.putl.harness.Session;

/** One verified host scope, shared providers, independent sessions. Close sessions first. */
public interface WorkspaceHandle extends AutoCloseable {
    String workspaceId();
    UserResources resources();
    Session openSession(Object... inputs);
    @Override void close();
}
