package online.putl.harness;

import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.core.RunCall;
import online.putl.harness.model.message.Message;

import java.util.List;

/** A single writer over a branch of a durable log. Approval waits hold no active generation. */
public interface Conversation extends AutoCloseable {
    default RunCall prompt(String text) { return prompt(new TaskRequest(text)); }
    RunCall prompt(TaskRequest task);
    RunCall resume(String reference);
    void recordToolResults(String reference, List<ToolOutcome> outcomes);
    List<Message> messages();
    List<ConversationEntry> entries();
    void branch(String entryId);
    void compact(String summary, int keepLastPrompts);
    @Override void close();
}
