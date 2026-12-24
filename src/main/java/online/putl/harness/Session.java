package online.putl.harness;

import online.putl.harness.core.RunResult;

/** Serial runs share session bindings. A handle stays alive until its last session closes. */
public final class Session implements AutoCloseable {
    private WorkspaceContext context;
    private final HarnessRuntime runtime;
    private boolean running;
    private Runnable release;

    Session(WorkspaceContext context, HarnessRuntime runtime, Runnable release) {
        this.context = context;
        this.runtime = runtime;
        this.release = release;
    }

    public RunResult run(String task) {
        return run(new TaskRequest(task));
    }

    public RunResult run(TaskRequest task) {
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
        try {
            closing.close();
        } finally {
            release.run();
            release = null;
        }
    }
}
