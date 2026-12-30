package online.putl.harness;

import online.putl.harness.core.RunResult;

import java.util.List;
import java.util.OptionalLong;

/** Serial runs share session bindings. A handle stays alive until its last session closes. */
public final class Session implements AutoCloseable {
    private WorkspaceContext context;
    private final HarnessRuntime runtime;
    private final SessionSkills skills;
    private boolean running;
    private Runnable release;

    Session(WorkspaceContext context, HarnessRuntime runtime, Runnable release, SessionSkills skills) {
        this.context = context;
        this.runtime = runtime;
        this.release = release;
        this.skills = skills;
    }

    public RunResult run(String task) {
        return run(new TaskRequest(task));
    }

    public RunResult run(TaskRequest task) {
        return run(task, List.of());
    }

    /** Activate only installed skills with complete tool dependencies, starting on the first turn. */
    public RunResult run(TaskRequest task, List<String> initialSkills) {
        synchronized (this) {
            if (context == null || running) throw new IllegalStateException("Session is closed or busy");
            running = true;
        }
        try {
            var selection = List.copyOf(initialSkills);
            if (!selection.isEmpty()) {
                if (skills == null) throw new IllegalStateException("Initial skills require an agent");
                if (!skills.activate(selection)) {
                    return new RunResult(RunResult.Status.DENIED, "Skill unavailable",
                            OptionalLong.empty(), List.of(), List.of());
                }
            }
            return runtime.run(context, task);
        } finally {
            if (skills != null) skills.clear();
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
