import online.putl.harness.ConversationStore;
import online.putl.harness.Harness;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.content.JsonObject;
import online.putl.harness.model.content.TextBlock;
import online.putl.harness.model.content.ToolCallBlock;
import online.putl.harness.model.message.AssistantMessage;
import online.putl.harness.model.message.StopReason;
import online.putl.harness.model.message.ToolResultMessage;
import online.putl.harness.runtime.tool.Tool;

import java.util.List;
import java.util.Map;

/** Two prompts, one real tool invocation and a deterministic local model. */
public class ContinueWriting {
    public static void main(String[] args) {
        var read = Tool.of(new Tool.Spec("readDraft", "读取已选稿件", Map.of()),
                invocation -> true, invocation -> "现在我们即将开始出发。");

        var model = ModelClient.of((request, output) -> {
            var draft = request.messages().stream().filter(ToolResultMessage.class::isInstance)
                    .map(ToolResultMessage.class::cast).findFirst();
            if (draft.isEmpty()) {
                var call = new ToolCallBlock("read-1", "readDraft", JsonObject.empty());
                return new AssistantMessage(List.of(call), StopReason.TOOL_USE);
            }
            var messages = request.messages();
            if (messages.get(messages.size() - 1) instanceof ToolResultMessage) {
                return AssistantMessage.text(((TextBlock) draft.get().content().get(0)).text());
            }
            output.text("我们");
            output.text("马上出发。");
            return AssistantMessage.text("我们马上出发。");
        });

        var harness = Harness.builder().model(model).tool(read).build();
        var store = ConversationStore.memory();
        try (var chat = harness.conversation(store)) {
            var first = chat.prompt("读一下我选中的稿件").result();
            System.out.println(first.message());
        }
        try (var chat = harness.conversation(store)) {
            var second = chat.prompt("精简上一句").onText(System.out::print).result();
            System.out.println();
            System.out.println("本次工具调用 " + second.observations().size() + " 次，历史 " + chat.messages().size() + " 条");
        }
    }
}
