package online.putl.harness.resource;

import java.util.ConcurrentModificationException;

/** The caller may know the object exists, but its requested revision or selection is unavailable. */
public final class ResourceConflictException extends ConcurrentModificationException {
    public ResourceConflictException() { super("Resource revision or selection unavailable"); }

    public ResourceConflictException(String message) { super(message); }
}
