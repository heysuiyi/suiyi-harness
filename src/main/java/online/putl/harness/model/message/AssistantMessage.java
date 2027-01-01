package online.putl.harness.model.message;

import online.putl.harness.model.content.AssistantBlock;
import online.putl.harness.model.content.TextBlock;
import online.putl.harness.model.content.ToolCallBlock;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/** One terminal response. Incomplete and failed responses may retain non-executable call fragments. */
public record AssistantMessage(List<AssistantBlock> content, StopReason stopReason, Usage usage,
                               ResponseInfo response) implements Message {
    public AssistantMessage {
        content = List.copyOf(content);
        Objects.requireNonNull(stopReason);
        Objects.requireNonNull(usage);
        Objects.requireNonNull(response);
        var calls = new HashSet<String>();
        for (var block : content) {
            if (block instanceof ToolCallBlock call && !calls.add(call.id())) {
                throw new IllegalArgumentException("Duplicate tool call id in one response");
            }
        }
        if (stopReason == StopReason.STOP && !calls.isEmpty()) {
            throw new IllegalArgumentException("STOP cannot request tools");
        }
        if (stopReason == StopReason.TOOL_USE && calls.isEmpty()) {
            throw new IllegalArgumentException("TOOL_USE requires a tool call");
        }
        for (int index : response.signatures().keySet()) {
            if (index >= content.size()) throw new IllegalArgumentException("Signature has no matching block");
        }
    }

    public AssistantMessage(List<AssistantBlock> content, StopReason stopReason) {
        this(content, stopReason, Usage.unknown(), ResponseInfo.unknown());
    }

    public static AssistantMessage text(String text) {
        return new AssistantMessage(List.of(TextBlock.of(text)), StopReason.STOP);
    }

    /** Concatenate answer text in source order, without including summaries or tool data. */
    public String text() {
        return content.stream().filter(TextBlock.class::isInstance).map(TextBlock.class::cast)
                .map(TextBlock::text).collect(Collectors.joining());
    }

    /** Occurrences, including partial calls. Check the stop reason and argument validity before dispatch. */
    public List<ToolCallBlock> toolCalls() {
        return content.stream().filter(ToolCallBlock.class::isInstance).map(ToolCallBlock.class::cast).toList();
    }

    public boolean hasToolCalls() { return content.stream().anyMatch(ToolCallBlock.class::isInstance); }

    @Override public String toString() { return "AssistantMessage[stopReason=" + stopReason + "]"; }
}
