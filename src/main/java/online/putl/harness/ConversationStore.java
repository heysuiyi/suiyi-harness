package online.putl.harness;

import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.model.message.Message;

import java.util.*;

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

        @Override public String toString() {
            return "Snapshot[version=" + version + ", messages=" + messages.size() + "]";
        }
    }

    static ConversationStore memory() { return new MemoryConversationStore(); }
}
