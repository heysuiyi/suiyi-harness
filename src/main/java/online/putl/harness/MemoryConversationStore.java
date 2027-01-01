package online.putl.harness;

import online.putl.harness.model.message.Message;

import java.util.*;

/** Append in place and copy only when someone requests a new immutable snapshot. */
final class MemoryConversationStore implements ConversationStore {
    private final List<Message> history = new ArrayList<>();
    private final Map<String, Receipt> receipts = new HashMap<>();
    private long version;
    private Optional<Continuation> continuation = Optional.empty();
    private Snapshot snapshot = Snapshot.empty();
    private Writer active;

    @Override public synchronized Snapshot load() {
        if (snapshot == null) snapshot = new Snapshot(version, history, continuation, receipts);
        return snapshot;
    }

    @Override public synchronized Writer acquire() {
        if (active != null) throw new IllegalStateException("Conversation is busy");
        active = new Writer() {
            @Override public void commit(long expectedVersion, Change change) {
                synchronized (MemoryConversationStore.this) {
                    if (active != this) throw new IllegalStateException("Writer is closed");
                    if (version != expectedVersion) throw new ConcurrentModificationException("Conversation changed");
                    change.receipt().ifPresent(receipt -> {
                        if (receipts.putIfAbsent(receipt.reference(), receipt) != null) {
                            throw new IllegalStateException("Duplicate approval receipt");
                        }
                    });
                    history.addAll(change.messages());
                    continuation = change.continuation();
                    version++;
                    snapshot = null;
                }
            }

            @Override public void close() {
                synchronized (MemoryConversationStore.this) {
                    if (active == this) active = null;
                }
            }
        };
        return active;
    }
}
