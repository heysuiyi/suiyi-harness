package online.putl.example.agents;

import online.putl.harness.agent.Agent;
import online.putl.harness.core.RunResult;

@Agent
interface WritingAgent {
    record ChatInput(Article.Access draft, String task, boolean requiresFactCheck) {}
    record ChatTurn(RunResult.Status status, String answer) {}
    record EditPreview(Article.Selection selection, String replacement) {
        boolean apply(String user) {
            return selection.draft().article().apply(user, selection, replacement);
        }
    }

    ChatTurn chat(ChatInput input);
    EditPreview polish(Article.Selection selection);
}
