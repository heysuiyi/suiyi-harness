package online.putl.example.coding;

import online.putl.harness.model.*;
import online.putl.harness.model.content.JsonObject;
import online.putl.harness.model.content.TextBlock;
import online.putl.harness.model.content.ToolCallBlock;
import online.putl.harness.model.message.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** An offline adapter with a small deterministic language. All tools still run through Harness. */
final class DemoModel implements ModelAdapter {
    @Override public AssistantMessage generate(ModelRequest request, ModelOutput output) {
        var messages = request.messages();
        var last = messages.get(messages.size() - 1);
        if (last instanceof ToolResultMessage result) {
            var content = ((TextBlock) result.content().get(0)).text();
            String prefix = "Demo · " + result.toolName() + (result.isError() ? " failed\n" : "\n");
            output.text(prefix);
            if (!content.isEmpty()) output.text(content);
            return AssistantMessage.text(prefix + content);
        }

        var input = ((UserMessage) last).content();
        var prompt = ((TextBlock) input.get(input.size() - 1)).text();
        var page = prompt.matches("(ls|read|grep|find) .*?--offset [0-9]+$")
                ? prompt.lastIndexOf(" --offset ") : -1;
        var offset = page < 0 ? "0" : prompt.substring(page + " --offset ".length());
        var words = (page < 0 ? prompt : prompt.substring(0, page)).split(" ", 2);
        var rest = words.length == 1 ? "" : words[1];
        var parts = rest.split(" \\| ", 3);
        var call = switch (words[0]) {
            case "read" -> tool("read", Map.of("path", rest, "offset", offset));
            case "grep", "find" -> tool(words[0], Map.of("path", ".", "query", rest, "offset", offset));
            case "skill" -> tool("load_skill", Map.of("name", rest));
            case "write" -> parts.length == 2 ? tool("write", Map.of("path", parts[0], "content", parts[1])) : null;
            case "edit" -> parts.length == 3
                    ? tool("edit", Map.of("path", parts[0], "oldText", parts[1], "newText", parts[2])) : null;
            case "shell" -> tool("shell", Map.of("command", rest));
            case "ls" -> tool("ls", Map.of("path", rest.isBlank() ? "." : rest, "offset", offset));
            default -> tool("ls", Map.of("path", ".", "offset", "0"));
        };
        if (call == null) return AssistantMessage.text("Use write PATH | TEXT or edit PATH | OLD | NEW");
        if (request.tools().stream().noneMatch(t -> t.name().equals(call.name())))
            return AssistantMessage.text("Unavailable in read-only mode");
        return new AssistantMessage(List.of(call), StopReason.TOOL_USE);
    }

    private static ToolCallBlock tool(String name, Map<String, String> arguments) {
        return new ToolCallBlock(UUID.randomUUID().toString(), name, JsonObject.of(arguments));
    }
}
