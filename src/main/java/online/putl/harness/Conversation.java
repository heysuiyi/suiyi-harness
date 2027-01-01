package online.putl.harness;

import online.putl.harness.core.RunCall;
import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.core.RunResult;
import online.putl.harness.model.message.Message;

import java.util.*;

import static online.putl.harness.core.RunResult.Status.DENIED;

/** Linear prompts over a verified workspace binding. Approval waits hold no running call. */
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
    public List<Message> messages() { return store.load().messages(); }

    public RunCall prompt(String text) { return prompt(new TaskRequest(text)); }

    public RunCall prompt(TaskRequest task) {
        Objects.requireNonNull(task);
        return new RunCall(call -> submit(task, call));
    }

    /** Record authoritative results for every actionable position. Never invokes a model or tool. */
    public void recordToolResults(String reference, List<ToolOutcome> outcomes) {
        Objects.requireNonNull(reference);
        enter();
        try (var writer = store.acquire()) {
            new ConversationJournal(writer, store.load()).record(reference, outcomes);
        } finally {
            leave();
        }
    }

    /** Continue from a settled preflight batch. Only the new decisions belong to this call. */
    public RunCall resume(String reference) {
        Objects.requireNonNull(reference);
        return new RunCall(call -> submit(null, reference, call));
    }

    private synchronized void enter() {
        if (context == null || running) throw new IllegalStateException("Conversation is closed or busy");
        running = true;
    }

    private synchronized void leave() { running = false; }

    RunResult submit(TaskRequest task, RunCall call) { return submit(task, null, call); }

    private RunResult submit(TaskRequest task, String reference, RunCall call) {
        enter();
        try (var writer = store.acquire()) {
            var journal = new ConversationJournal(writer, store.load());
            var resume = journal.begin(reference);
            if (resume != null && (!call.initialSkills().isEmpty() || call.approvalMode().isPresent())) {
                throw new IllegalStateException("A continuation retains its approval mode and skills");
            }
            var mode = resume == null ? call.approvalMode().or(approvals::defaultId) : resume.approvalMode();
            var approval = approvals.resolve(mode.orElse(null));
            if (mode.isPresent() && approval == null) return denied("Approval mode unavailable");
            var active = resume == null ? call.initialSkills() : resume.skills();
            if (!active.isEmpty()) {
                if (skills == null) throw new IllegalStateException("Initial skills require an agent");
                if (!skills.activate(active)) return denied("Skill unavailable");
            }
            return runtime.run(context, resume == null ? task : resume.task(), approval, call, journal, resume,
                    mode, skills);
        } finally {
            if (skills != null) skills.clear();
            leave();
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
