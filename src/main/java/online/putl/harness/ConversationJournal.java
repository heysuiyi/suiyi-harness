package online.putl.harness;

import online.putl.harness.ConversationStore.*;
import online.putl.harness.ConversationEntry.Boundary;
import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.core.StageJournal;
import online.putl.harness.core.RunResult;
import online.putl.harness.core.port.TurnCompletion;
import online.putl.harness.model.message.*;

import java.util.*;

/** Linear transitions for a single writer. The store, never a stream listener, owns the durable boundary. */
final class ConversationJournal {
    private final Writer writer;
    private final Snapshot start;
    private long version;
    private Continuation current;
    private WorkspaceHistory scoped;
    private int messageCount;
    private int stageStart;
    private boolean independentStart;

    ConversationJournal(Writer writer, Snapshot start) {
        this.writer = writer;
        this.start = start;
        version = start.version();
        messageCount = start.messages().size();
        current = start.continuation().orElse(null);
    }

    void record(String reference, List<ToolOutcome> outcomes) {
        var sorted = outcomes.stream().sorted(Comparator.comparingInt(ToolOutcome::index)).toList();
        var prior = start.receipts().get(reference);
        if (prior != null) {
            if (!prior.outcomes().equals(sorted)) throw new IllegalStateException("Conflicting tool results");
            return;
        }
        var pending = require(reference);
        var resolved = pending.turn().resolve(sorted);
        var messages = pending.turn().messages(start.messages(), resolved.lastBatch());
        int end = messages.isEmpty() ? -1 : messageCount + messages.size();
        commit(messages, pending.at(resolved, pending.resources(), pending.skills()), new Receipt(reference, sorted, end));
    }

    private Continuation require(String reference) {
        if (current == null || !current.reference().equals(reference)) {
            throw new IllegalStateException("No matching approval to resume");
        }
        return current;
    }

    Continuation begin(String reference) {
        if (reference != null) require(reference);
        if (current != null && !current.turn().calls().isEmpty()) {
            throw new IllegalStateException("Record the outstanding tool results first");
        }
        return reference == null ? null : current;
    }

    StageJournal stage(boolean singleRole, boolean model, boolean independent,
                       Continuation resume, StageResources resources, SessionSkills skills) {
        var projection = start.projection();
        var raw = start.messages();
        stageStart = resume == null ? messageCount : resume.messageStart();
        independentStart = independent && model && resume == null && messageCount == raw.size();
        int first = raw.size();
        if (resume != null && resume.turn().model()) {
            // A follow-up can precede the first tool call. Tool counts cannot identify the stage boundary.
            first = stageStart;
            if (first < projection.offset() || first >= raw.size() || !(raw.get(first) instanceof UserMessage)) {
                throw new IllegalStateException("Missing paused prompt");
            }
        }
        var previous = new ArrayList<Message>();
        var settled = Set.<Integer>of();
        String summary = null;
        if (model && singleRole && resources.scoped()) {
            scoped = new WorkspaceHistory(resources, start, first, independent);
            previous.addAll(scoped.previous());
            summary = scoped.summary();
        } else if (singleRole && !independent) {
            previous.addAll(raw.subList(projection.offset(), first));
            settled = projection.settledEnds();
            summary = projection.summary().orElse(null);
        }
        return new StageJournal(List.copyOf(previous), raw.subList(first, raw.size()),
                settled, summary, scoped == null ? TurnCompletion.NONE : scoped,
                resume == null ? null : resume.turn(), (messages, position) -> {
            if (position == null) advance(messages);
            else commit(messages, resume.at(position, resources.snapshot(), skills == null ? List.of() : skills.active()), null);
        });
    }

    void accept(RunResult result) {
        if (scoped == null) return;
        var entry = scoped.accepted(messageCount, result.observations());
        writer.commit(version, new Change(List.of(), Optional.empty(), Optional.empty(), List.of(entry)));
        version++;
    }

    private void advance(List<Message> messages) {
        if (messages.isEmpty() && current == null) return;
        // A failed generation has not produced a new decision. Preserve the retry point.
        boolean retryable = messages.size() == 1 && messages.get(0) instanceof AssistantMessage reply
                && (reply.stopReason() == StopReason.ERROR || reply.stopReason() == StopReason.ABORTED);
        commit(messages, retryable ? current : null, null);
    }

    void pause(Continuation next) {
        if (start.receipts().containsKey(next.reference())) {
            throw new IllegalStateException("Approval reference already used");
        }
        commit(List.of(), next.startingAt(stageStart), null);
    }

    private void commit(List<Message> messages, Continuation next, Receipt receipt) {
        var boundary = Boundary.NORMAL;
        if (!messages.isEmpty() && messages.get(0) instanceof UserMessage) {
            if (independentStart) boundary = Boundary.INDEPENDENT;
            else if (messageCount > stageStart) boundary = Boundary.SUPPLEMENT;
        }
        writer.commit(version, new Change(messages, Optional.ofNullable(next), Optional.ofNullable(receipt),
                List.of(), Optional.empty(), boundary));
        independentStart = false;
        version++;
        messageCount += messages.size();
        current = next;
    }
}
