package online.putl.harness.model.message;

import online.putl.harness.model.content.DataBlock;
import online.putl.harness.model.content.TextBlock;

import java.util.List;

public record UserMessage(List<DataBlock> content) implements Message {
    public UserMessage {
        content = List.copyOf(content);
        if (content.isEmpty()) throw new IllegalArgumentException("Missing user content");
    }

    public static UserMessage text(String text) { return new UserMessage(List.of(TextBlock.of(text))); }

    @Override public String toString() { return "UserMessage[redacted]"; }
}
