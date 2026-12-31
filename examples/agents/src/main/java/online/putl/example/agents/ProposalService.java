package online.putl.example.agents;

import online.putl.harness.core.RunResult;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

import static online.putl.example.agents.ProposalService.Status.*;

/** In-memory application example. A real service persists the immutable proposal and receipt. */
final class ProposalService {
    record Edit(int start, String before, String after) {
        boolean matches(Article.Access draft) {
            return !before.isBlank() && !after.isBlank() && !before.equals(after)
                    && draft.original().text().startsWith(before, start);
        }
    }

    /** Host-issued delegation for a single user, draft revision and exact typo correction. */
    static final class Delegation {
        private final Article.Access draft;
        private final Edit edit;
        private final Instant expires;
        private boolean revoked;

        Delegation(Article.Access draft, Edit edit, Instant expires) {
            this.draft = draft;
            this.edit = edit;
            this.expires = expires;
        }

        synchronized void revoke() { revoked = true; }

        synchronized boolean covers(Proposal p) {
            return !revoked && Instant.now().isBefore(expires)
                    && draft.equals(p.input.draft()) && edit.equals(p.edit);
        }
    }

    enum Status { PENDING, REVIEWING, WAITING, DENIED, STALE, CANCELLED, SAVED }
    enum Reviewer { NONE, AUTHOR, ASSISTANT }
    record Operation(String messageId, String reference, Edit edit, Status status, Reviewer reviewer,
                     String reason, OptionalInt savedVersion) {}

    private static final class Proposal {
        final String reference = UUID.randomUUID().toString();
        final WritingAgent.ChatInput input;
        final Edit edit;
        Status status = PENDING;
        Reviewer reviewer = Reviewer.NONE;
        String reason = "";
        OptionalInt savedVersion = OptionalInt.empty();

        Proposal(WritingAgent.ChatInput input, Edit edit) {
            this.input = input;
            this.edit = edit;
        }

        Operation snapshot() {
            return new Operation(input.messageId(), reference, edit, status, reviewer, reason, savedVersion);
        }

        synchronized Operation cancel() {
            if (status == REVIEWING || status == WAITING || status == PENDING) status = CANCELLED;
            return snapshot();
        }

        synchronized Operation confirm(boolean approve) {
            if (status == WAITING) {
                reviewer = Reviewer.AUTHOR;
                if (approve) commit();
                else status = DENIED;
            }
            return snapshot();
        }

        void apply(ApprovalAgent.Opinion opinion) {
            reason = opinion.reason();
            reviewer = Reviewer.ASSISTANT;
            switch (opinion.verdict()) {
                case PASS -> commit();
                case REJECT -> status = DENIED;
                case ASK_USER -> status = WAITING;
            }
        }

        private void commit() {
            var draft = input.draft();
            var selection = new Article.Selection(draft, edit.start(), edit.start() + edit.before().length(), edit.before());
            savedVersion = draft.article().apply(draft.user(), selection, edit.after());
            status = savedVersion.isPresent() ? SAVED : STALE;
        }
    }

    private final Map<String, Proposal> byMessage = new ConcurrentHashMap<>();
    private final ApprovalAgent approval;
    private final Delegation delegation;

    ProposalService() {
        approval = null;
        delegation = null;
    }

    ProposalService(ApprovalAgent approval, Delegation delegation) {
        this.approval = Objects.requireNonNull(approval);
        this.delegation = Objects.requireNonNull(delegation);
    }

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
        var draft = p.input.draft();
        synchronized (p) {
            if (p.status != PENDING) return p.snapshot();
            if (!draft.editable()) p.status = STALE;
            else if (p.input.mode() != WritingAgent.Mode.ASSISTED || delegation == null
                    || !businessAllows(p.edit) || !delegation.covers(p)) p.status = WAITING;
            else p.status = REVIEWING;
            if (p.status != REVIEWING) return p.snapshot();
        }

        // The writing session has closed. Never hold the proposal lock during a model call.
        var material = new ApprovalAgent.Material(p.input.task(), draft.original().version(),
                p.edit.before(), p.edit.after(), () -> canReview(p));
        ApprovalAgent.ReviewOutcome outcome;
        try {
            outcome = approval.review(material);
        } catch (CancellationException cancelled) {
            outcome = new ApprovalAgent.ReviewOutcome(RunResult.Status.CANCELLED, Optional.empty());
        } catch (RuntimeException unavailable) {
            return timeout(user, messageId, reference);
        }
        synchronized (p) {
            if (p.status != REVIEWING) return p.snapshot();
            if (outcome.status() == RunResult.Status.CANCELLED) return p.cancel();
            synchronized (delegation) {
                if (!canReview(p) || outcome.status() == RunResult.Status.DENIED) p.status = STALE;
                else if (outcome.status() == RunResult.Status.COMPLETED) {
                    outcome.opinion().filter(ApprovalAgent.Opinion::valid)
                            .ifPresentOrElse(p::apply, () -> p.status = WAITING);
                } else p.status = WAITING;
            }
            return p.snapshot();
        }
    }

    // This demo permits only this known spelling correction, never arbitrary rewrites.
    private static boolean businessAllows(Edit edit) {
        return edit.before().equals("以经") && edit.after().equals("已经");
    }

    private boolean canReview(Proposal p) {
        synchronized (p) {
            return p.status == REVIEWING && p.input.draft().editable() && p.input.draft().sendable()
                    && businessAllows(p.edit) && delegation.covers(p);
        }
    }

    Operation timeout(String user, String messageId, String reference) {
        var p = require(user, messageId, reference);
        synchronized (p) {
            if (p.status == REVIEWING) p.status = canReview(p) ? WAITING : STALE;
            return p.snapshot();
        }
    }

    Operation cancel(String user, String messageId, String reference) {
        return require(user, messageId, reference).cancel();
    }

    Operation confirm(String user, String messageId, String reference, boolean approve) {
        return require(user, messageId, reference).confirm(approve);
    }
}
