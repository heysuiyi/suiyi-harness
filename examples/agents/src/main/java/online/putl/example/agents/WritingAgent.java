package online.putl.example.agents;

import online.putl.harness.agent.Agent;
import online.putl.harness.core.RunResult;

import java.util.Optional;
import java.util.UUID;

@Agent
interface WritingAgent {
    enum Mode { MANUAL, ASSISTED, READ_ONLY }

    record ChatInput(Article.Access draft, String task, boolean requiresFactCheck, Mode mode,
                     String messageId, String model) {
        public ChatInput {
            if (mode == null) mode = Mode.MANUAL;
        }

        ChatInput(Article.Access draft, String task, boolean requiresFactCheck, Mode mode) {
            this(draft, task, requiresFactCheck, mode, UUID.randomUUID().toString(), null);
        }
    }
    record ChatTurn(RunResult.Status status, String answer, Optional<String> pending) {
        static ChatTurn from(RunResult result) {
            return new ChatTurn(result.status(), result.message(),
                    result.status() == RunResult.Status.NEEDS_INPUT ? result.pauseReference() : Optional.empty());
        }
    }
    record EditPreview(Article.Selection selection, String replacement) {
        boolean apply(String user) {
            return selection.draft().article().apply(user, selection, replacement).isPresent();
        }
    }

    ChatTurn chat(ChatInput input);
    EditPreview polish(Article.Selection selection);
}
