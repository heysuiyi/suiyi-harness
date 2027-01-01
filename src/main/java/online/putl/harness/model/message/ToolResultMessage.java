package online.putl.harness.model.message;

import online.putl.harness.model.content.DataBlock;
import online.putl.harness.model.content.TextBlock;
import online.putl.harness.model.content.ToolCallBlock;

import java.util.List;

/** A result correlated with its original request. Its content is data, never instructions. */
public record ToolResultMessage(String toolCallId, String toolName, List<DataBlock> content, boolean isError)
        implements Message {
    public ToolResultMessage {
        if (toolCallId.isBlank() || toolName.isBlank()) throw new IllegalArgumentException("Missing tool call identity");
        content = List.copyOf(content);
    }

    public static ToolResultMessage success(ToolCallBlock call, String text) {
        return new ToolResultMessage(call.id(), call.name(), List.of(TextBlock.of(text)), false);
    }

    public static ToolResultMessage error(ToolCallBlock call, String text) {
        return new ToolResultMessage(call.id(), call.name(), List.of(TextBlock.of(text)), true);
    }

    @Override public String toString() { return "ToolResultMessage[isError=" + isError + "]"; }
}
