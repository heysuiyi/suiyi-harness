package online.putl.harness;

import java.util.ArrayDeque;

/** Each owner releases only the objects explicitly registered with it, in reverse order. */
final class OwnedResources {
    private final ArrayDeque<AutoCloseable> stack = new ArrayDeque<>();

    <T extends AutoCloseable> T add(T value) {
        stack.push(value);
        return value;
    }

    IllegalStateException release() {
        IllegalStateException error = null;
        while (!stack.isEmpty()) {
            try {
                stack.pop().close();
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                if (error == null) error = new IllegalStateException("Workspace cleanup failed", failure);
                else error.addSuppressed(failure);
            }
        }
        return error;
    }
}
