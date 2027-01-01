package online.putl.harness.resource;

import online.putl.harness.Conversation;
import online.putl.harness.ConversationStore;

/** One verified host scope, shared providers, independent conversations. Close conversations first. */
public interface WorkspaceHandle extends AutoCloseable {
    String workspaceId();
    UserResources resources();
    default Conversation conversation(Object... inputs) {
        return conversation(ConversationStore.memory(), inputs);
    }
    Conversation conversation(ConversationStore store, Object... inputs);
    @Override void close();
}
