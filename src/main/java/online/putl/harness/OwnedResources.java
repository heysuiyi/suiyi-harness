package online.putl.harness;

import java.util.ArrayDeque;
import java.util.function.Supplier;

/** Each owner releases only the objects explicitly registered with it, in reverse order. */
final class OwnedResources implements AutoCloseable {
    private final ArrayDeque<AutoCloseable> stack = new ArrayDeque<>();

    <T extends AutoCloseable> T add(T value) {
        stack.push(value);
        return value;
    }

    /** On failure the caller keeps the original exception, even when rollback fails too. */
    static <T> T open(Supplier<T> create, Runnable rollback) {
        try {
            return create.get();
        } catch (RuntimeException | Error failure) {
            try {
                rollback.run();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @Override public void close() {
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
        if (error != null) throw error;
    }
}
