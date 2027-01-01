package online.putl.harness;

import online.putl.harness.approval.ApprovalDescriptor;
import online.putl.harness.config.ResolvedHarnessOptions;
import online.putl.harness.core.RunCall;
import online.putl.harness.resource.WorkspaceHandle;

import java.util.List;
import java.util.Optional;

/** Thread-safe application entry point. Each conversation has its own scope and history. */
public interface Harness {
    static HarnessBuilder builder() { return new HarnessBuilder(); }

    RunCall run(String text, Object... inputs);
    RunCall run(TaskRequest task, Object... inputs);
    Conversation conversation(Object... inputs);
    Conversation conversation(ConversationStore store, Object... inputs);
    WorkspaceHandle openWorkspace(String workspaceId, Object verifiedScope);
    ResolvedHarnessOptions resolvedOptions();
    List<ApprovalDescriptor> approvalModes();
    Optional<String> defaultApprovalId();
}
