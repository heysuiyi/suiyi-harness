package online.putl.harness;

import online.putl.harness.approval.Approval;
import online.putl.harness.core.*;
import online.putl.harness.core.port.TurnRuntime;

import java.util.Optional;
import java.util.function.Supplier;

@FunctionalInterface
interface AgentRuntime {
    record Submission(TaskRequest task, Approval approval, RunCall call, ConversationJournal journal,
                      Continuation resume, Optional<String> approvalMode, SessionSkills skills) {}

    RunResult run(WorkspaceContext workspace, Submission submission);

    @FunctionalInterface
    interface LoopFactory {
        AgentLoop create(Supplier<? extends TurnRuntime> runtime);
    }
}
