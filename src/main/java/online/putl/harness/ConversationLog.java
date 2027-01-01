package online.putl.harness;

import online.putl.harness.ConversationEntry.*;
import online.putl.harness.ConversationStore.*;
import online.putl.harness.model.message.UserMessage;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

/** Single-writer state machine shared by memory, JSONL replay, and host snapshot transitions. */
final class ConversationLog {
    /** A whole transition occupies a single JSONL record, including commits with no new nodes. */
    record Commit(int format, long version, List<ConversationEntry> entries, Optional<String> leafId,
                  Optional<Continuation> continuation, Optional<Receipt> receipt) {
        Commit {
            if (format != 1) throw new IllegalArgumentException("Unsupported conversation log format");
            entries = List.copyOf(entries);
            Objects.requireNonNull(leafId);
            Objects.requireNonNull(continuation);
            Objects.requireNonNull(receipt);
        }
        @Override public String toString() { return "Commit[version=" + version + "]"; }
    }

    private final List<ConversationEntry> entries = new ArrayList<>();
    private final Map<String, Integer> messageCounts = new HashMap<>();
    private final Map<String, Receipt> receipts = new HashMap<>();
    private Optional<String> leafId;
    private Optional<Continuation> continuation;
    private long version;
    private Snapshot snapshot;

    ConversationLog() { this(Snapshot.empty()); }

    ConversationLog(Snapshot start) {
        snapshot = start;
        version = start.version();
        leafId = start.leafId();
        continuation = start.continuation();
        receipts.putAll(start.receipts());
        for (var entry : start.entries()) {
            int count = count(entry.parentId()) + (entry.content() instanceof MessageEntry ? 1 : 0);
            if (messageCounts.putIfAbsent(entry.id(), count) != null) {
                throw new IllegalArgumentException("Duplicate conversation entry");
            }
            entries.add(entry);
        }
        count(leafId);
    }

    Snapshot snapshot() {
        if (snapshot == null) snapshot = new Snapshot(version, entries, leafId, continuation, receipts);
        return snapshot;
    }

    private int count(Optional<String> id) {
        if (id.isEmpty()) return 0;
        Integer count = messageCounts.get(id.get());
        if (count == null) throw new IllegalArgumentException("Unknown conversation entry");
        return count;
    }

    Commit prepare(long expected, Change change) {
        if (expected != version) throw new ConcurrentModificationException("Conversation changed");
        var batch = new ArrayList<ConversationEntry>();
        var leaf = leafId;
        var next = change.continuation();
        var receipt = change.receipt();
        if (change.edit().isPresent()) {
            if (continuation.isPresent()) throw new IllegalStateException("Resume the pending turn before editing history");
            if (change.edit().get() instanceof Branch branch) {
                leaf = Optional.of(branch.entryId());
                count(leaf);
            } else if (change.edit().get() instanceof Compact compact) {
                var first = firstKeptPrompt(compact.keepLastPrompts(), Optional.empty());
                leaf = append(batch, leaf, new Compaction(compact.summary(), first));
            }
        } else {
            for (var message : change.messages()) {
                leaf = append(batch, leaf, new MessageEntry(message, batch.isEmpty() ? change.boundary() : Boundary.NORMAL));
            }
            if (receipt.isPresent() && receipt.get().messageEnd() >= 0) {
                var result = receipt.get();
                receipt = Optional.of(new Receipt(result.reference(), result.outcomes(), result.messageEnd(), leaf));
            }
            for (var extra : change.extra()) leaf = append(batch, leaf, extra);
            if (!change.extra().isEmpty() && change.messages().isEmpty() && receipt.isEmpty() && next.isEmpty()) {
                next = continuation;
            }
        }
        return new Commit(1, Math.incrementExact(version), batch, leaf, next, receipt);
    }

    private static Optional<String> append(List<ConversationEntry> batch, Optional<String> parent, Content content) {
        var entry = new ConversationEntry(UUID.randomUUID().toString(), parent, Instant.now(), content);
        batch.add(entry);
        return Optional.of(entry.id());
    }

    /** Walk only the retained suffix, stopping by prompt count (write) or node ID (replay). */
    private Optional<String> firstKeptPrompt(int remaining, Optional<String> boundary) {
        var target = leafId;
        Optional<String> priorCutoff = Optional.empty();
        Optional<String> first = Optional.empty();
        for (int i = entries.size() - 1; i >= 0 && remaining > 0 && target.isPresent(); i--) {
            var entry = entries.get(i);
            if (!target.get().equals(entry.id())) continue;
            if (entry.content() instanceof Compaction cutoff && priorCutoff.isEmpty()) {
                priorCutoff = cutoff.firstKeptEntryId();
                if (priorCutoff.isEmpty()) break;
            }
            if (entry.content() instanceof MessageEntry item && item.message() instanceof UserMessage) {
                first = target;
                remaining--;
                if (item.independent() || first.equals(boundary)) break;
            }
            if (target.equals(priorCutoff)) break;
            target = entry.parentId();
        }
        return first;
    }

    void apply(Commit commit) { apply(commit, ignored -> {}); }

    /** Validate completely before crossing the durable boundary. Never publish a failed write in memory. */
    void apply(Commit commit, Consumer<Commit> persist) {
        if (commit.version() != Math.incrementExact(version)) throw new IllegalStateException("Non-sequential commit");
        var parent = leafId;
        int size = count(parent);
        var added = new HashMap<String, Integer>();
        Optional<String> messageEnd = Optional.empty();
        for (var entry : commit.entries()) {
            if (!parent.equals(entry.parentId()) || messageCounts.containsKey(entry.id()) || added.containsKey(entry.id())) {
                throw new IllegalArgumentException("Broken conversation chain");
            }
            parent = Optional.of(entry.id());
            if (entry.content() instanceof MessageEntry) {
                size++;
                messageEnd = parent;
            }
            if (entry.content() instanceof Compaction cutoff) {
                if (continuation.isPresent() || commit.entries().size() != 1
                        || commit.continuation().isPresent() || commit.receipt().isPresent()) {
                    throw new IllegalStateException("Invalid compaction transition");
                }
                var boundary = cutoff.firstKeptEntryId();
                if (boundary.isPresent() && !boundary.equals(firstKeptPrompt(Integer.MAX_VALUE, boundary))) {
                    throw new IllegalArgumentException("Broken compaction boundary");
                }
            }
            added.put(entry.id(), size);
        }
        if (!parent.equals(commit.leafId())) {
            if (!added.isEmpty() || commit.leafId().isEmpty() || continuation.isPresent()
                    || commit.continuation().isPresent() || commit.receipt().isPresent()) {
                throw new IllegalArgumentException("Invalid branch transition");
            }
            count(commit.leafId());
        }
        if (commit.receipt().isPresent()) {
            var result = commit.receipt().get();
            if (receipts.containsKey(result.reference())) throw new IllegalStateException("Duplicate approval receipt");
            if (result.messageEnd() == -1 ? result.endEntryId().isPresent()
                    : result.messageEnd() != size || messageEnd.isEmpty() || !messageEnd.equals(result.endEntryId())) {
                throw new IllegalArgumentException("Invalid receipt position");
            }
        }
        persist.accept(commit);
        entries.addAll(commit.entries());
        messageCounts.putAll(added);
        leafId = commit.leafId();
        continuation = commit.continuation();
        commit.receipt().ifPresent(value -> receipts.put(value.reference(), value));
        version = commit.version();
        snapshot = null;
    }
}
