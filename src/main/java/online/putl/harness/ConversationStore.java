package online.putl.harness;

import online.putl.harness.model.message.Message;

import java.util.ArrayList;
import java.util.List;

/** Private, append-only model history for one verified conversation and identity. */
public interface ConversationStore {
    List<Message> load();

    /** Append the immutable messages from one submission, including incomplete exchanges. */
    void append(List<Message> messages);

    static ConversationStore memory() {
        return new ConversationStore() {
            private final List<Message> history = new ArrayList<>();

            @Override public synchronized List<Message> load() { return List.copyOf(history); }
            @Override public synchronized void append(List<Message> messages) { history.addAll(messages); }
        };
    }
}
