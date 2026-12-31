package online.putl.harness.approval;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Eligible positions in original order. Invalid positions are absent, so indices may have gaps. */
public final class ApprovalRequest {
    private final List<ApprovalItem> items;
    private final BooleanSupplier cancelled;
    private final Object token = new Object();

    public ApprovalRequest(List<ApprovalItem> items, BooleanSupplier cancelled) {
        this.items = List.copyOf(items);
        this.cancelled = Objects.requireNonNull(cancelled);
        if (this.items.isEmpty()) throw new IllegalArgumentException("Missing review items");
        int last = -1;
        for (var item : this.items) {
            if (item.index() <= last) throw new IllegalArgumentException("Invalid review positions");
            last = item.index();
        }
    }

    public List<ApprovalItem> items() { return items; }
    public BooleanSupplier cancelled() { return cancelled; }

    public ApprovalResult decide(Function<ApprovalItem, ApprovalDecision> rule) {
        Objects.requireNonNull(rule);
        var answers = new ArrayList<ApprovalResult.Answer>(items.size());
        for (var item : items) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            answers.add(new ApprovalResult.Answer(item.index(), rule.apply(item)));
        }
        return new ApprovalResult(token, answers);
    }

    /** Pass the raw answers, without first collapsing duplicate positions into a map. */
    public ApprovalResult match(List<ApprovalResult.Answer> answers) {
        var byIndex = new HashMap<Integer, ApprovalResult.Answer>();
        for (var answer : answers) {
            if (byIndex.putIfAbsent(answer.index(), answer) != null) {
                throw new IllegalArgumentException("Duplicate review position");
            }
        }
        if (byIndex.size() != items.size()) throw new IllegalArgumentException("Incorrect review count");
        var ordered = new ArrayList<ApprovalResult.Answer>(items.size());
        for (var item : items) {
            var answer = byIndex.get(item.index());
            if (answer == null) throw new IllegalArgumentException("Mismatched review positions");
            ordered.add(answer);
        }
        return new ApprovalResult(token, ordered);
    }

    /** Reject stale answers, including a result for another batch with exactly the same positions. */
    public List<ApprovalResult.Answer> verify(ApprovalResult result) { return result.verify(token); }
}
