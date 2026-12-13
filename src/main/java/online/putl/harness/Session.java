package online.putl.harness;

import online.putl.harness.core.RunResult;

/** One open workspace. Only the session owns its lifetime and excludes concurrent runs. */
public final class Session implements AutoCloseable {
    private WorkspaceContext context;
    private final HarnessRuntime runtime;
    private boolean running;

    Session(WorkspaceContext context, HarnessRuntime runtime) {
        this.context = context;
        this.runtime = runtime;
    }

    public RunResult run(String task) {
        if (task.isBlank()) throw new IllegalArgumentException("Empty task");
        synchronized (this) {
            if (context == null || running) throw new IllegalStateException("Session is closed or busy");
            running = true;
        }
        try {
            return runtime.run(context, task);
        } finally {
            synchronized (this) {
                running = false;
            }
        }
    }

    @Override
    public void close() {
        WorkspaceContext closing;
        synchronized (this) {
            if (running) throw new IllegalStateException("Session still running");
            if (context == null) return;
            closing = context;
            context = null;
        }
        closing.close();
    }
}
