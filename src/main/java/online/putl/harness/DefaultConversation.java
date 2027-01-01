package online.putl.harness;

import online.putl.harness.core.RunCall;
import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.core.RunResult;
import online.putl.harness.model.message.Message;

import java.util.*;

import static online.putl.harness.core.RunResult.Status.DENIED;

/** Linear prompts over a verified workspace binding. Approval waits hold no running call. */
final class DefaultConversation implements Conversation {
    private WorkspaceContext context;
    private final AgentRuntime runtime;
    private final SessionSkills skills;
    private final ApprovalRegistry approvals;
    private final ConversationStore store;
    private final Optional<String> workspaceId;
    private static final String BINDING = "workspace.binding";
    private boolean running;
    private Runnable release;

    DefaultConversation(WorkspaceContext context, AgentRuntime runtime, Runnable release, SessionSkills skills,
                 ApprovalRegistry approvals, ConversationStore store) {
        this.context = context;
        this.runtime = runtime;
        this.release = release;
        this.skills = skills;
        this.approvals = approvals;
        this.store = Objects.requireNonNull(store);
        this.workspaceId = context.workspaceId();
    }

    /** Inspect the whole log, including other branches. A branch cannot discard the store binding. */
    private ConversationStore.Snapshot snapshot() {
        var snapshot = store.load();
        if (snapshot.entries().isEmpty()) return snapshot;
        var binding = snapshot.entries().get(0).content();
        if (binding instanceof ConversationEntry.Custom custom && BINDING.equals(custom.type())) {
            if (workspaceId.isEmpty() || !workspaceId.get().equals(custom.data().get("workspace"))) {
                throw new SecurityException("Conversation belongs to a different workspace");
            }
        } else if (workspaceId.isPresent()) {
            throw new SecurityException("Conversation is not bound to this workspace");
        }
        return snapshot;
    }

    private ConversationJournal journal(ConversationStore.Writer writer) {
        var initial = snapshot();
        if (initial.entries().isEmpty() && workspaceId.isPresent()) {
            var fields = online.putl.harness.model.content.JsonObject.of(Map.of("workspace", workspaceId.get()));
            writer.commit(initial.version(), ConversationStore.Change.custom(BINDING, fields));
            initial = snapshot();
        }
        return new ConversationJournal(writer, initial);
    }

    /** A snapshot of submitted model exchanges. Current workspace instructions are rebuilt each turn. */
    public List<Message> messages() { return snapshot().messages(); }

    @Override public List<ConversationEntry> entries() { return snapshot().entries(); }

    @Override public void branch(String entryId) { update(ConversationStore.Change.branch(entryId)); }

    @Override public void compact(String summary, int keepLastPrompts) {
        update(ConversationStore.Change.compact(summary, keepLastPrompts));
    }

    private void update(ConversationStore.Change change) {
        enter();
        try (var writer = store.acquire()) {
            var snapshot = snapshot();
            if (snapshot.entries().isEmpty()) throw new IllegalStateException("No history to edit");
            if (snapshot.continuation().isPresent()) throw new IllegalStateException("Pending continuation");
            writer.commit(snapshot.version(), change);
        } finally {
            leave();
        }
    }

    public RunCall prompt(TaskRequest task) {
        Objects.requireNonNull(task);
        return new RunCall(call -> submit(task, call));
    }

    /** Record authoritative results for every actionable position. Never invokes a model or tool. */
    public void recordToolResults(String reference, List<ToolOutcome> outcomes) {
        Objects.requireNonNull(reference);
        enter();
        try (var writer = store.acquire()) {
            journal(writer).record(reference, outcomes);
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
            var journal = journal(writer);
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
            return runtime.run(context, new AgentRuntime.Submission(resume == null ? task : resume.task(),
                    approval, call, journal, resume, mode, skills));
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
