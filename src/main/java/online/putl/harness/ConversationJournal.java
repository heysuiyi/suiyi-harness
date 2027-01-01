package online.putl.harness;

import online.putl.harness.ConversationStore.*;
import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.core.StageJournal;
import online.putl.harness.model.message.*;

import java.util.*;

/** Linear transitions for a single writer. The store, never a stream listener, owns the durable boundary. */
final class ConversationJournal {
    private final Writer writer;
    private final Snapshot start;
    private long version;
    private Continuation current;

    ConversationJournal(Writer writer, Snapshot start) {
        this.writer = writer;
        this.start = start;
        version = start.version();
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
        var results = pending.turn().resolve(sorted);
        var messages = pending.turn().messages(start.messages(), results);
        int end = messages.isEmpty() ? -1 : start.messages().size() + messages.size();
        commit(messages, pending, new Receipt(reference, sorted, end));
    }

    private Continuation require(String reference) {
        if (current == null || !current.reference().equals(reference)) {
            throw new IllegalStateException("No matching approval to resume");
        }
        return current;
    }

    Continuation begin(String reference) {
        if (reference != null) require(reference);
        if (current != null && !start.receipts().containsKey(current.reference())) {
            throw new IllegalStateException("Record the outstanding tool results first");
        }
        return reference == null ? null : current;
    }

    StageJournal stage(boolean singleRole, Continuation resume) {
        var history = singleRole ? start.messages() : List.<Message>of();
        var settled = new HashSet<Integer>();
        if (singleRole) start.receipts().values().forEach(receipt -> settled.add(receipt.messageEnd()));
        if (resume == null) return new StageJournal(history, settled, null, List.of(), this::advance);
        if (!singleRole && resume.turn().model()) {
            int index = start.messages().size();
            while (index > 0 && !(start.messages().get(--index) instanceof UserMessage)) {}
            history = start.messages().subList(index, start.messages().size());
        }
        var results = resume.turn().resolve(start.receipts().get(resume.reference()).outcomes());
        return new StageJournal(history, settled, resume.turn(), results, this::advance);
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
        commit(List.of(), next, null);
    }

    private void commit(List<Message> messages, Continuation next, Receipt receipt) {
        writer.commit(version, new Change(messages, Optional.ofNullable(next), Optional.ofNullable(receipt)));
        version++;
        current = next;
    }
}
