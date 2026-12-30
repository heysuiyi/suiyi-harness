package online.putl.example.agents;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory application example. A real service persists the immutable proposal and receipt. */
final class ProposalService {
    record Edit(int start, String before, String after) {
        boolean matches(Article.Access draft) {
            return !before.isBlank() && !after.isBlank() && !before.equals(after)
                    && draft.original().text().startsWith(before, start);
        }
    }

    enum Status { PENDING, WAITING, DENIED, STALE, SAVED }
    record Operation(String messageId, String reference, Edit edit, Status status) {}

    private static final class Proposal {
        final String reference = UUID.randomUUID().toString();
        final WritingAgent.ChatInput input;
        final Edit edit;
        Status status = Status.PENDING;

        Proposal(WritingAgent.ChatInput input, Edit edit) {
            this.input = input;
            this.edit = edit;
        }

        Operation snapshot() { return new Operation(input.messageId(), reference, edit, status); }

        void commit() {
            var draft = input.draft();
            var selection = new Article.Selection(draft, edit.start(), edit.start() + edit.before().length(), edit.before());
            status = draft.article().apply(draft.user(), selection, edit.after()) ? Status.SAVED : Status.STALE;
        }
    }

    private final Map<String, Proposal> byMessage = new ConcurrentHashMap<>();

    Optional<String> create(WritingAgent.ChatInput input, Edit edit) {
        if (input.mode() == WritingAgent.Mode.READ_ONLY || !input.draft().editable() || !edit.matches(input.draft())) {
            return Optional.empty();
        }
        var p = byMessage.computeIfAbsent(input.messageId(), id -> new Proposal(input, edit));
        return p.input.equals(input) && p.edit.equals(edit) ? Optional.of(p.reference) : Optional.empty();
    }

    private Proposal require(String user, String messageId, String reference) {
        var p = byMessage.get(messageId);
        if (p == null || !p.input.draft().user().equals(user) || !p.reference.equals(reference)) {
            throw new SecurityException("Proposal unavailable");
        }
        return p;
    }

    Operation route(String user, String messageId, String reference) {
        var p = require(user, messageId, reference);
        synchronized (p) {
            if (p.status == Status.PENDING) p.status = p.input.draft().editable() ? Status.WAITING : Status.STALE;
            return p.snapshot();
        }
    }

    Operation confirm(String user, String messageId, String reference, boolean approve) {
        var p = require(user, messageId, reference);
        synchronized (p) {
            if (p.status == Status.WAITING) {
                if (approve) p.commit();
                else p.status = Status.DENIED;
            }
            return p.snapshot();
        }
    }
}
