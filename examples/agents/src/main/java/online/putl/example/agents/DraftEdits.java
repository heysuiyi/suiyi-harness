package online.putl.example.agents;

import online.putl.harness.approval.*;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.time.*;
import java.util.*;

import static online.putl.harness.approval.ApprovalDecision.*;

/** In-memory host. A real service stores commands and receipts in the same transaction as each edit. */
final class DraftEdits {
    record Target(String article, int version) {}
    record Message(String user, String id, List<Target> targets, boolean readOnly, boolean doubleCheck) {}
    record Edit(int slot, String before, String after) {}
    record Fix(String user, Target target, String before, String after) {}
    record Entry(int index, ApprovalDecision decision, Fix fix) {}
    enum State { SAVED, DENIED, CONFLICT, CANCELLED, EXPIRED }

    private record Operation(String user, String message, String article) {}
    private record Receipt(Fix fix, State state) {}
    private static final class Draft {
        final String ref = UUID.randomUUID().toString();
        final Message message;
        final List<Entry> entries;
        final Instant expires;
        boolean active;
        Set<Integer> awaitingFinalCheck;
        List<State> result;

        Draft(Message message, List<Entry> entries, Instant expires) {
            this.message = message;
            this.entries = List.copyOf(entries);
            this.expires = expires;
        }
    }

    private final Clock clock;
    private final Map<String, Article> articles;
    private final Map<Fix, Instant> grants = new HashMap<>();
    private final Map<Operation, Receipt> receipts = new HashMap<>();
    private final Map<String, Draft> byMessage = new HashMap<>();
    private final Map<String, Draft> byReference = new HashMap<>();

    DraftEdits(Clock clock, Map<String, Article> articles) {
        this.clock = clock;
        this.articles = Map.copyOf(articles);
    }

    /** The host authenticates the user and fixes the selected revisions before the writing model runs. */
    Message open(String user, List<String> keys, boolean readOnly) {
        return open(user, keys, readOnly, false);
    }

    Message open(String user, List<String> keys, boolean readOnly, boolean doubleCheck) {
        if (keys.isEmpty() || keys.size() > 3 || new HashSet<>(keys).size() != keys.size()) {
            throw new IllegalArgumentException("Select one to three distinct drafts");
        }
        var targets = keys.stream().map(k -> new Target(k, articles.get(k).open(user).original().version())).toList();
        return new Message(user, UUID.randomUUID().toString(), targets, readOnly, doubleCheck);
    }

    Article.Access access(String user, Target target) { return articles.get(target.article()).open(user); }

    static Fix fix(Message message, Edit edit) {
        return new Fix(message.user(), message.targets().get(edit.slot()), edit.before(), edit.after());
    }

    boolean editable(Fix fix) {
        var draft = access(fix.user(), fix.target());
        return draft.editable() && draft.original().version() == fix.target().version()
                && draft.original().text().startsWith(fix.before());
    }

    synchronized void delegate(Fix fix, Instant until) {
        if (!fix.before().equals("以经") || !fix.after().equals("已经") || !editable(fix)) {
            throw new IllegalArgumentException("Only the specified typo may be delegated");
        }
        grants.put(fix, until);
    }

    synchronized void revoke(Fix fix) { grants.remove(fix); }

    synchronized boolean delegated(Fix fix) {
        return clock.instant().isBefore(grants.getOrDefault(fix, Instant.MIN))
                && editable(fix) && access(fix.user(), fix.target()).sendable();
    }

    /** Both the immediate handler and a later confirmation enter this exact method. */
    synchronized State apply(Message message, Fix fix, boolean requireDelegation) {
        if (message.readOnly() || !message.user().equals(fix.user()) || !message.targets().contains(fix.target())) {
            return State.DENIED;
        }
        var key = new Operation(message.user(), message.id(), fix.target().article());
        var prior = receipts.get(key);
        if (prior != null) return prior.fix().equals(fix) ? prior.state() : State.DENIED;
        var draft = access(fix.user(), fix.target());
        if (!draft.editable()) return State.DENIED;
        if (draft.original().version() != fix.target().version()
                || !draft.original().text().startsWith(fix.before())) return State.CONFLICT;
        if (requireDelegation && !delegated(fix)) return State.DENIED;
        var selection = new Article.Selection(draft, 0, fix.before().length(), fix.before());
        var version = draft.article().apply(fix.user(), selection, fix.after());
        if (version.isEmpty()) return State.CONFLICT;
        receipts.put(key, new Receipt(fix, State.SAVED));
        return State.SAVED;
    }

    Tool.Result submit(Message message, Edit edit, boolean delegated) {
        return switch (apply(message, fix(message, edit), delegated)) {
            case SAVED -> Tool.Result.next(new Observation.Output("已保存"));
            case CONFLICT -> Tool.Result.conflict("原版本已变化，未保存");
            default -> Tool.Result.denied();
        };
    }

    /** Convert every actionable position to a stable command before publishing any draft. */
    synchronized Optional<String> save(Message message, PendingBatch batch) {
        var entries = new ArrayList<Entry>();
        var seen = new HashSet<Target>();
        for (var item : batch.items()) {
            if (item.decision() == DENY) {
                entries.add(new Entry(item.index(), DENY, null));
                continue;
            }
            var command = item.command().orElseThrow();
            var edit = command.input(Edit.class);
            if (message.readOnly() || !command.call().name().equals("edit_draft") || edit.isEmpty()
                    || item.channel().isPresent()) return Optional.empty();
            var fix = fix(message, edit.get());
            if (!seen.add(fix.target()) || !editable(fix)) return Optional.empty();
            entries.add(new Entry(item.index(), item.decision(), fix));
        }
        var draft = byMessage.computeIfAbsent(message.id(),
                k -> new Draft(message, entries, clock.instant().plusSeconds(300)));
        if (!draft.message.equals(message) || !draft.entries.equals(entries)) return Optional.empty();
        byReference.put(draft.ref, draft);
        return Optional.of(draft.ref);
    }

    synchronized void activate(Message message, RunResult result) {
        if (result.status() != RunResult.Status.NEEDS_INPUT || result.pauseReference().isEmpty()) return;
        var draft = byReference.get(result.pauseReference().get());
        if (draft == null || !draft.message.equals(message)) throw new SecurityException("Invalid handoff");
        draft.active = true;
    }

    private Draft require(String user, String reference) {
        var draft = byReference.get(reference);
        if (draft == null || !draft.active || !draft.message.user().equals(user)) {
            throw new SecurityException("Unavailable batch");
        }
        return draft;
    }

    synchronized List<Entry> entries(String user, String ref) { return require(user, ref).entries; }

    synchronized List<State> cancel(String user, String ref) {
        var draft = require(user, ref);
        if (draft.result == null) draft.result = Collections.nCopies(draft.entries.size(), State.CANCELLED);
        return draft.result;
    }

    private static Set<Integer> verifiedSelection(Draft draft, Set<Integer> selections) {
        var selected = Set.copyOf(selections);
        for (int i : selected) {
            if (i < 0 || i >= draft.entries.size() || draft.entries.get(i).decision() != PENDING) {
                throw new IllegalArgumentException("Not a selectable operation");
            }
        }
        return selected;
    }

    /** Optional first step for a product that asks the author to check the exact selection twice. */
    synchronized void select(String user, String ref, Set<Integer> selections) {
        var draft = require(user, ref);
        if (draft.result != null) return;
        var selected = verifiedSelection(draft, selections);
        if (draft.awaitingFinalCheck != null && !draft.awaitingFinalCheck.equals(selected)) {
            throw new IllegalArgumentException("Selection already fixed");
        }
        draft.awaitingFinalCheck = selected;
    }

    synchronized List<State> confirm(String user, String ref, Set<Integer> selections) {
        var draft = require(user, ref);
        if (draft.result != null) return draft.result;
        var selected = verifiedSelection(draft, selections);
        if (draft.message.doubleCheck() && draft.awaitingFinalCheck == null) {
            throw new IllegalStateException("Check the selection first");
        }
        if (draft.awaitingFinalCheck != null && !draft.awaitingFinalCheck.equals(selected)) {
            throw new IllegalArgumentException("Confirm the original selection");
        }
        if (!clock.instant().isBefore(draft.expires)) {
            draft.result = Collections.nCopies(draft.entries.size(), State.EXPIRED);
            return draft.result;
        }
        draft.result = draft.entries.stream().map(entry -> switch (entry.decision()) {
            case DENY -> State.DENIED;
            case ALLOW -> apply(draft.message, entry.fix(), true);
            case PENDING -> selected.contains(entry.index()) ? apply(draft.message, entry.fix(), false) : State.DENIED;
        }).toList();
        return draft.result;
    }
}
