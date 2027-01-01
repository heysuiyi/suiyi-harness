import online.putl.harness.*;
import online.putl.harness.approval.*;
import online.putl.harness.core.RunResult;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;

import static online.putl.harness.runtime.tool.ExecutionMode.SERIAL;

/** One verified author, one draft and one approval. All state is in memory for this example. */
public class ResumeWriting {
    static final class Draft implements Communication {
        String text = "我以经完成了初稿。";
        int version = 1;
        String reference;
        PendingBatch.Command proposal;
        boolean active;
        ToolOutcome receipt;

        String target() { return "draft-" + version; }

        @Override public Optional<String> deferTools(PendingBatch batch) {
            if (batch.items().size() != 1 || proposal != null) return Optional.empty();
            proposal = batch.items().get(0).command().orElseThrow();
            reference = UUID.randomUUID().toString();
            return Optional.of(reference);
        }

        String present(RunResult result) {
            if (result.status() != RunResult.Status.NEEDS_INPUT || !result.pauseReference().orElseThrow().equals(reference)) {
                throw new IllegalStateException("No matching proposal");
            }
            active = true;
            System.out.println("待确认　" + text + " → " + proposal.call().arguments().get("text"));
            return reference;
        }

        synchronized String save(String expected, String replacement) {
            if (!target().equals(expected)) throw new ConcurrentModificationException();
            text = replacement;
            return "已保存至版本 " + ++version;
        }

        synchronized ToolOutcome confirm(String reference) {
            if (!active || !this.reference.equals(reference)) throw new SecurityException();
            if (receipt == null) {
                String expected = proposal.target().orElseThrow();
                receipt = target().equals(expected)
                        ? ToolOutcome.success(0, save(expected, proposal.call().arguments().get("text")))
                        : new ToolOutcome(0, Observation.Status.CONFLICT, "稿件版本已变化，未保存");
            }
            return receipt;
        }
    }

    public static void main(String[] args) {
        boolean continueAfterSave = !List.of(args).contains("--save-only");
        var draft = new Draft();
        var store = ConversationStore.memory();
        var model = ModelClient.of((request, output) -> {
            var messages = request.messages();
            if (messages.get(messages.size() - 1) instanceof ToolResultMessage result) {
                String answer = ((TextBlock) result.content().get(0)).text();
                output.text(answer);
                return AssistantMessage.text(answer);
            }
            var edit = new ToolCallBlock("edit-1", "edit", JsonObject.of(Map.of("text", "我已经完成了初稿。")));
            return new AssistantMessage(List.of(edit), StopReason.TOOL_USE);
        });
        var edit = Tool.of(new Tool.Spec("edit", "更新稿件", Map.of("text", "新正文")),
                i -> i.target().isPresent(), i -> draft.save(i.target().orElseThrow(), i.call().arguments().get("text")));
        var app = Harness.builder().model(model).standardApprovals()
                .tool(edit, SERIAL, ReviewSpec.of(RiskLevel.HIGH))
                .workspace(ctx -> {
                    ctx.communication(draft);
                    ctx.contribute(view -> view.target("edit", draft.target()));
                }).build();

        String ref;
        try (var chat = app.conversation(store)) {
            ref = draft.present(chat.prompt("修正错别字并保存").result());
        }

        // A later request can repeat confirmation and delivery without changing either history twice.
        try (var chat = app.conversation(store)) {
            chat.recordToolResults(ref, List.of(draft.confirm(ref)));
            chat.recordToolResults(ref, List.of(draft.confirm(ref)));
            if (continueAfterSave) chat.resume(ref).onText(System.out::println).result();
            if (draft.version != 2 || chat.messages().size() != (continueAfterSave ? 4 : 3)) throw new AssertionError();
            System.out.println("写入 1 次，历史 " + chat.messages().size() + " 条");
        }
    }
}
