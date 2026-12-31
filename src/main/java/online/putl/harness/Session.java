package online.putl.harness;

import online.putl.harness.core.RunResult;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/** Serial runs share session bindings. A handle stays alive until its last session closes. */
public final class Session implements AutoCloseable {
    private WorkspaceContext context;
    private final HarnessRuntime.Runner runtime;
    private final SessionSkills skills;
    private final ApprovalRegistry approvals;
    private boolean running;
    private Runnable release;

    Session(WorkspaceContext context, HarnessRuntime.Runner runtime, Runnable release, SessionSkills skills,
            ApprovalRegistry approvals) {
        this.context = context;
        this.runtime = runtime;
        this.release = release;
        this.skills = skills;
        this.approvals = approvals;
    }

    /** Configure a single submission without reserving the session or starting a model request. */
    public Execution newRun(TaskRequest task) { return new Execution(Objects.requireNonNull(task)); }

    public final class Execution {
        private final TaskRequest task;
        private List<String> initialSkills = List.of();
        private String mode;
        private boolean started;

        private Execution(TaskRequest task) { this.task = task; }

        public synchronized Execution skills(String... names) {
            requireUnused();
            initialSkills = List.of(names);
            return this;
        }

        public synchronized Execution approvalMode(String id) {
            requireUnused();
            mode = Objects.requireNonNullElse(id, "");
            return this;
        }

        private void requireUnused() {
            if (started) throw new IllegalStateException("Execution already started");
        }

        public RunResult run() {
            synchronized (this) {
                requireUnused();
                started = true;
            }
            return Session.this.run(task, initialSkills, mode);
        }
    }

    public RunResult run(String task) { return run(new TaskRequest(task)); }
    public RunResult run(TaskRequest task) { return run(task, List.of()); }

    /** Activate only installed skills with complete tool dependencies, starting on the first turn. */
    public RunResult run(TaskRequest task, List<String> initialSkills) {
        return run(task, initialSkills, null);
    }

    private RunResult run(TaskRequest task, List<String> initialSkills, String mode) {
        synchronized (this) {
            if (context == null || running) throw new IllegalStateException("Session is closed or busy");
            running = true;
        }
        try {
            var approval = approvals.resolve(mode);
            if (mode != null && approval == null) {
                return new RunResult(RunResult.Status.DENIED, "Approval mode unavailable",
                        OptionalLong.empty(), List.of(), List.of());
            }
            var selection = List.copyOf(initialSkills);
            if (!selection.isEmpty()) {
                if (skills == null) throw new IllegalStateException("Initial skills require an agent");
                if (!skills.activate(selection)) {
                    return new RunResult(RunResult.Status.DENIED, "Skill unavailable",
                            OptionalLong.empty(), List.of(), List.of());
                }
            }
            return runtime.run(context, task, approval);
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
