package online.putl.harness.resource;

import java.util.ConcurrentModificationException;

/** The caller may know the object exists, but its requested revision or selection is unavailable. */
public final class ResourceConflictException extends ConcurrentModificationException {
    @java.io.Serial private static final long serialVersionUID = 987673907641857606L;

    public ResourceConflictException() { super("Resource revision or selection unavailable"); }

    public ResourceConflictException(String message) { super(message); }
}
