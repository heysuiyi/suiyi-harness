package online.putl.example.agents;

import online.putl.harness.core.RunResult;

import java.util.Optional;
import java.util.UUID;

/** One conversation, one writer. Only an operation status accompanies its reply. */
record ChatService(WritingAgent writer, ProposalService proposals) {
    record Reply(RunResult.Status status, String answer, Optional<ProposalService.Operation> operation) {}

    Reply send(Article.Access draft, String task, WritingAgent.Mode mode) {
        return send(draft, task, mode, null);
    }

    Reply send(Article.Access draft, String task, WritingAgent.Mode mode, String model) {
        var input = new WritingAgent.ChatInput(draft, task, false, mode, UUID.randomUUID().toString(), model);
        var turn = writer.chat(input);
        var operation = turn.pending().map(ref -> proposals.route(draft.user(), input.messageId(), ref));
        return new Reply(turn.status(), turn.answer(), operation);
    }
}
