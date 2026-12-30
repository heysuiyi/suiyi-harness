package online.putl.example.agents;

import online.putl.harness.agent.Agent;
import online.putl.harness.core.RunResult;

@Agent
interface WritingAgent {
    record ChatInput(Article.Access draft, String task, boolean requiresFactCheck) {}
    record ChatTurn(RunResult.Status status, String answer) {}

    ChatTurn chat(ChatInput input);
}
