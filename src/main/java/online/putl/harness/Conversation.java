package online.putl.harness;

import online.putl.harness.core.RunCall;
import online.putl.harness.core.RunResult;
import online.putl.harness.model.message.Message;

import java.util.*;

import static online.putl.harness.core.RunResult.Status.DENIED;

/** Serial prompts over one workspace binding. Each submission has fresh limits, skills and approval mode. */
public final class Conversation implements AutoCloseable {
    private WorkspaceContext context;
    private final HarnessRuntime.Runner runtime;
    private final SessionSkills skills;
    private final ApprovalRegistry approvals;
    private final ConversationStore store;
    private boolean running;
    private Runnable release;

    Conversation(WorkspaceContext context, HarnessRuntime.Runner runtime, Runnable release, SessionSkills skills,
                 ApprovalRegistry approvals, ConversationStore store) {
        this.context = context;
        this.runtime = runtime;
        this.release = release;
        this.skills = skills;
        this.approvals = approvals;
        this.store = Objects.requireNonNull(store);
    }

    /** A snapshot of submitted model exchanges. Current workspace instructions are rebuilt each turn. */
    public List<Message> messages() { return List.copyOf(store.load()); }

    public RunCall prompt(String text) { return prompt(new TaskRequest(text)); }

    public RunCall prompt(TaskRequest task) {
        Objects.requireNonNull(task);
        return new RunCall(call -> submit(task, call));
    }

    RunResult submit(TaskRequest task, RunCall call) {
        synchronized (this) {
            if (context == null || running) throw new IllegalStateException("Conversation is closed or busy");
            running = true;
        }
        try {
            var mode = call.approvalMode();
            var approval = approvals.resolve(mode.orElse(null));
            if (mode.isPresent() && approval == null) return denied("Approval mode unavailable");
            if (!call.initialSkills().isEmpty()) {
                if (skills == null) throw new IllegalStateException("Initial skills require an agent");
                if (!skills.activate(call.initialSkills())) return denied("Skill unavailable");
            }
            try {
                return runtime.run(context, task, approval, call, messages());
            } finally {
                var submitted = call.messages();
                if (!submitted.isEmpty()) store.append(submitted);
            }
        } finally {
            if (skills != null) skills.clear();
            synchronized (this) { running = false; }
        }
    }

    private static RunResult denied(String message) {
        return new RunResult(DENIED, message, OptionalLong.empty(), List.of(), List.of());
    }

    @Override public void close() {
        WorkspaceContext closing;
        synchronized (this) {
            if (running) throw new IllegalStateException("Conversation still running");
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
