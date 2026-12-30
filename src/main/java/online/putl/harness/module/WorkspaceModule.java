package online.putl.harness.module;

import online.putl.harness.Workspace;

/** Reusable declarations only. Bind the current user's resources when the session opens. */
@FunctionalInterface
public interface WorkspaceModule {
    void configure(Workspace.Builder workspace);
}
