package online.putl.harness;

import online.putl.harness.ConversationEntry.*;
import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.model.content.JsonObject;
import online.putl.harness.model.message.Message;
import online.putl.harness.model.message.UserMessage;
import online.putl.harness.model.message.ToolResultMessage;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/** Private, ordered history for one verified conversation, principal and workspace. */
public interface ConversationStore {
    Snapshot load();

    /** Claim one submission. Waiting for approval never holds a writer. */
    Writer acquire();

    interface Writer extends AutoCloseable {
        /** Append entries, update the leaf, continuation and receipt, and advance the version atomically. */
        void commit(long expectedVersion, Change change);
        @Override void close();
    }

    /** An approval reference is unique across the entire conversation, including inactive branches. */
    record Receipt(String reference, List<ToolOutcome> outcomes, int messageEnd, Optional<String> endEntryId) {
        public Receipt {
            if (reference.isBlank() || messageEnd < -1) throw new IllegalArgumentException("Invalid receipt");
            outcomes = List.copyOf(outcomes);
            Objects.requireNonNull(endEntryId);
        }

        public Receipt(String reference, List<ToolOutcome> outcomes, int messageEnd) {
            this(reference, outcomes, messageEnd, Optional.empty());
        }

        @Override public String toString() { return "Receipt[results=" + outcomes.size() + "]"; }
    }

    sealed interface Edit permits Branch, Compact {}
    record Branch(String entryId) implements Edit {
        public Branch {
            if (entryId.isBlank()) throw new IllegalArgumentException("Missing branch point");
        }
    }

    record Compact(String summary, int keepLastPrompts) implements Edit {
        public Compact {
            if (summary.isBlank() || keepLastPrompts < 0) throw new IllegalArgumentException("Invalid compaction");
        }
        @Override public String toString() { return "Compact[keepLastPrompts=" + keepLastPrompts + "]"; }
    }

    record Change(List<Message> messages, Optional<Continuation> continuation, Optional<Receipt> receipt,
                  List<Content> extra, Optional<Edit> edit, Boundary boundary) {
        public Change {
            messages = List.copyOf(messages);
            Objects.requireNonNull(continuation);
            Objects.requireNonNull(receipt);
            extra = List.copyOf(extra);
            Objects.requireNonNull(boundary);
            if (boundary != Boundary.NORMAL && (messages.isEmpty() || !(messages.get(0) instanceof UserMessage))) {
                throw new IllegalArgumentException("A task boundary must begin with a user message");
            }
            if (extra.stream().anyMatch(content -> !(content instanceof Custom))) {
                throw new IllegalArgumentException("Only custom metadata can accompany a message");
            }
            if (edit.isPresent() && (!messages.isEmpty() || continuation.isPresent()
                    || receipt.isPresent() || !extra.isEmpty())) {
                throw new IllegalArgumentException("A history edit must be a separate commit");
            }
        }

        public Change(List<Message> messages, Optional<Continuation> continuation, Optional<Receipt> receipt,
                      List<Content> extra) {
            this(messages, continuation, receipt, extra, Optional.empty(), Boundary.NORMAL);
        }

        public Change(List<Message> messages, Optional<Continuation> continuation, Optional<Receipt> receipt) {
            this(messages, continuation, receipt, List.of());
        }

        public static Change append(List<Message> messages) {
            return new Change(messages, Optional.empty(), Optional.empty());
        }

        public static Change custom(String type, JsonObject data) {
            return new Change(List.of(), Optional.empty(), Optional.empty(), List.of(new Custom(type, data)));
        }

        public static Change branch(String entryId) { return edit(new Branch(entryId)); }

        public static Change compact(String summary, int keepLastPrompts) {
            return edit(new Compact(summary, keepLastPrompts));
        }

        private static Change edit(Edit edit) {
            return new Change(List.of(), Optional.empty(), Optional.empty(), List.of(), Optional.of(edit), Boundary.NORMAL);
        }

        @Override public String toString() { return "Change[messages=" + messages.size() + "]"; }
    }

    /** Coordinates in settledEnds refer to messages in this projection, excluding the summary. */
    record Projection(Optional<String> summary, List<Message> messages, int offset, Set<Integer> settledEnds) {
        public Projection {
            Objects.requireNonNull(summary);
            messages = List.copyOf(messages);
            settledEnds = Set.copyOf(settledEnds);
        }
        @Override public String toString() { return "Projection[messages=" + messages.size() + "]"; }
    }

    /** All entries in append order. The leaf selects the active path, including any compactions. */
    record Snapshot(long version, List<ConversationEntry> entries, Optional<String> leafId,
                    Optional<Continuation> continuation, Map<String, Receipt> receipts) {
        public Snapshot {
            if (version < 0) throw new IllegalArgumentException("Invalid version");
            entries = List.copyOf(entries);
            Objects.requireNonNull(leafId);
            Objects.requireNonNull(continuation);
            receipts = Map.copyOf(receipts);
        }

        public static Snapshot empty() {
            return new Snapshot(0, List.of(), Optional.empty(), Optional.empty(), Map.of());
        }

        /** Shared transition for host stores. Persist the result with an atomic version compare-and-set. */
        public Snapshot next(Change change) {
            var log = new ConversationLog(this);
            log.apply(log.prepare(version, change));
            return log.snapshot();
        }

        public List<ConversationEntry> branch() {
            var path = new ArrayDeque<ConversationEntry>();
            visitAncestors(path::addFirst);
            return List.copyOf(path);
        }

        private void visitAncestors(Consumer<ConversationEntry> visitor) {
            String target = leafId.orElse(null);
            for (int i = entries.size() - 1; i >= 0 && target != null; i--) {
                var entry = entries.get(i);
                if (!entry.id().equals(target)) continue;
                visitor.accept(entry);
                target = entry.parentId().orElse(null);
            }
            if (target != null) throw new IllegalStateException("Missing history ancestor");
        }

        /** Original messages on the active path, including the compacted prefix and failed attempts. */
        public List<Message> messages() {
            var messages = new ArrayDeque<Message>();
            visitAncestors(entry -> {
                if (entry.content() instanceof MessageEntry item) messages.addFirst(item.message());
            });
            return List.copyOf(messages);
        }

        public Set<Integer> settledEnds() { return view(false).settledEnds(); }

        /** Only the latest summary on this path takes effect. No summary is inserted into the transcript. */
        public Projection projection() { return view(true); }

        private Projection view(boolean compact) {
            var path = branch();
            var ends = new HashSet<String>();
            for (var receipt : receipts.values()) receipt.endEntryId().ifPresent(ends::add);
            int first = 0;
            Optional<String> summary = Optional.empty();
            if (compact) {
                for (int i = path.size() - 1; i >= 0; i--) {
                    if (path.get(i).content() instanceof MessageEntry item && item.independent()) {
                        first = i;
                        break;
                    }
                    if (!(path.get(i).content() instanceof Compaction cutoff)) continue;
                    summary = Optional.of(cutoff.summary());
                    first = i + 1;
                    if (cutoff.firstKeptEntryId().isPresent()) {
                        String id = cutoff.firstKeptEntryId().get();
                        first = i - 1;
                        while (first >= 0 && !path.get(first).id().equals(id)) first--;
                        if (first < 0) throw new IllegalStateException("Missing compaction boundary");
                    }
                    break;
                }
            }
            var messages = new ArrayList<Message>();
            var settled = new HashSet<Integer>();
            int offset = 0;
            for (int i = 0; i < path.size(); i++) {
                var entry = path.get(i);
                if (!(entry.content() instanceof MessageEntry item)) continue;
                if (i < first) {
                    offset++;
                    continue;
                }
                // A steering message follows an authorized model request, unlike an unrelated
                // prompt after cancellation or an incomplete exchange. Preserve the preceding batch.
                if (item.boundary() == Boundary.SUPPLEMENT && !messages.isEmpty()
                        && messages.get(messages.size() - 1) instanceof ToolResultMessage) {
                    settled.add(messages.size());
                }
                messages.add(item.message());
                if (ends.contains(entry.id())) settled.add(messages.size());
            }
            return new Projection(summary, messages, offset, settled);
        }

        @Override public String toString() {
            return "Snapshot[version=" + version + ", entries=" + entries.size() + "]";
        }
    }

    static ConversationStore memory() { return new MemoryConversationStore(); }

    /** One trusted, private path per conversation. Records are plain UTF-8 JSON Lines. */
    static ConversationStore jsonl(Path path) { return new JsonlConversationStore(path); }
}
