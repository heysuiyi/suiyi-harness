import online.putl.harness.model.*;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;

import java.util.List;
import java.util.Map;

/** Two fixed exchanges with a local model stub. No API key, network or tool runtime. */
public class Generate {
    public static void main(String[] args) {
        var client = ModelClient.of(Generate::respond);
        var read = ToolDefinition.of("readDraft", "读取已选稿件", Map.of(
                "type", "object", "properties", Map.of("id", Map.of("type", "string")),
                "required", List.of("id")));
        var request = ModelRequest.builder().system("给出一句改写建议。")
                .user("看看我选中的稿件。").tool(read).build();

        var first = client.generate(request).result();
        if (first.stopReason() != StopReason.TOOL_USE || first.toolCalls().size() != 1) {
            throw new IllegalStateException("Expected one read request");
        }
        var readCall = first.toolCalls().get(0);
        if (!read.name().equals(readCall.name()) || !"draft-1".equals(readCall.arguments().get("id"))) {
            throw new IllegalArgumentException("This example only allows reading draft-1");
        }
        var result = ToolResultMessage.success(readCall, "现在我们即将开始出发。");
        var next = ModelRequest.builder().messages(request.messages()).message(first).message(result).build();

        var call = client.generate(next).onText(System.out::print);
        var answer = call.result();
        System.out.println();
        if (answer != call.result() || answer.stopReason() != StopReason.STOP) {
            throw new IllegalStateException("Expected one completed generation");
        }
        System.out.println("第二轮输入 " + next.messages().size() + " 条消息，终止原因 " + answer.stopReason());
    }

    private static AssistantMessage respond(ModelRequest request, ModelOutput output) {
        var messages = request.messages();
        if (messages.get(messages.size() - 1) instanceof ToolResultMessage result) {
            var original = (TextBlock) result.content().get(0);
            String prefix = "把「" + original.text() + "」";
            String suggestion = "改成「我们马上出发。」";
            output.text(prefix);
            output.text(suggestion);
            return AssistantMessage.text(prefix + suggestion);
        }
        var call = new ToolCallBlock("read-1", "readDraft", JsonObject.of(Map.of("id", "draft-1")));
        return new AssistantMessage(List.of(call), StopReason.TOOL_USE);
    }
}
