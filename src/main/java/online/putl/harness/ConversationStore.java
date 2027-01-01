package online.putl.harness;

import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.model.message.Message;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Private, ordered history for one verified conversation, principal and workspace. */
public interface ConversationStore {
    Snapshot load();

    /**
     * Claim one submission, failing if another writer is active. Release on close or loss of the
     * owning process. An approval wait spans submissions and never holds a writer.
     */
    Writer acquire();

    interface Writer extends AutoCloseable {
        /** Atomically append the messages, replace the continuation, add the receipt and advance the version. */
        void commit(long expectedVersion, Change change);
        @Override void close();
    }

    record Receipt(String reference, List<ToolOutcome> outcomes, int messageEnd) {
        public Receipt { outcomes = List.copyOf(outcomes); }
        @Override public String toString() { return "Receipt[results=" + outcomes.size() + "]"; }
    }

    record Change(List<Message> messages, Optional<Continuation> continuation, Optional<Receipt> receipt) {
        public Change {
            messages = List.copyOf(messages);
            Objects.requireNonNull(continuation);
            Objects.requireNonNull(receipt);
        }

        public static Change append(List<Message> messages) {
            return new Change(messages, Optional.empty(), Optional.empty());
        }
    }

    record Snapshot(long version, List<Message> messages, Optional<Continuation> continuation,
                    Map<String, Receipt> receipts) {
        public Snapshot {
            messages = List.copyOf(messages);
            Objects.requireNonNull(continuation);
            receipts = Map.copyOf(receipts);
        }

        public static Snapshot empty() { return new Snapshot(0, List.of(), Optional.empty(), Map.of()); }

        public Snapshot apply(long expectedVersion, Change change) {
            if (version != expectedVersion) throw new ConcurrentModificationException("Conversation changed");
            var history = messages;
            if (!change.messages().isEmpty()) {
                history = new ArrayList<>(messages);
                history.addAll(change.messages());
            }
            var recorded = receipts;
            if (change.receipt().isPresent()) {
                var receipt = change.receipt().get();
                recorded = new HashMap<>(receipts);
                if (recorded.putIfAbsent(receipt.reference(), receipt) != null) {
                    throw new IllegalStateException("Duplicate approval receipt");
                }
            }
            return new Snapshot(version + 1, history, change.continuation(), recorded);
        }

        @Override public String toString() {
            return "Snapshot[version=" + version + ", messages=" + messages.size() + "]";
        }
    }

    static ConversationStore memory() {
        return new ConversationStore() {
            private volatile Snapshot head = Snapshot.empty();
            private final AtomicBoolean busy = new AtomicBoolean();

            @Override public Snapshot load() { return head; }

            @Override public Writer acquire() {
                if (!busy.compareAndSet(false, true)) throw new IllegalStateException("Conversation is busy");
                return new Writer() {
                    private boolean closed;

                    @Override public void commit(long expectedVersion, Change change) {
                        if (closed) throw new IllegalStateException("Writer is closed");
                        head = head.apply(expectedVersion, change);
                    }

                    @Override public void close() {
                        if (closed) return;
                        closed = true;
                        busy.set(false);
                    }
                };
            }
        };
    }
}
