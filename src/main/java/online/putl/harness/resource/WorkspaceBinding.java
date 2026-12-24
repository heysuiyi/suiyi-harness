package online.putl.harness.resource;

/** Provided during provider construction. Explicitly owned objects close with the workspace handle. */
public interface WorkspaceBinding {
    String workspaceId();
    String provider();
    <T> T scope(Class<T> type);
    <T extends AutoCloseable> T own(T resource);
}
