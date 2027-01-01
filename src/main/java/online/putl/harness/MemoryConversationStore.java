package online.putl.harness;

/** Append in place and copy only when someone requests a new immutable snapshot. */
final class MemoryConversationStore implements ConversationStore {
    private final ConversationLog log = new ConversationLog();
    private Writer active;

    @Override public synchronized Snapshot load() { return log.snapshot(); }

    @Override public synchronized Writer acquire() {
        if (active != null) throw new IllegalStateException("Conversation is busy");
        active = new Writer() {
            @Override public void commit(long expectedVersion, Change change) {
                synchronized (MemoryConversationStore.this) {
                    if (active != this) throw new IllegalStateException("Writer is closed");
                    log.apply(log.prepare(expectedVersion, change));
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
