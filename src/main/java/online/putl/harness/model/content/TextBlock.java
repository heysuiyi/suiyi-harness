package online.putl.harness.model.content;

import java.util.Objects;

public record TextBlock(String text) implements DataBlock, AssistantBlock {
    public TextBlock { Objects.requireNonNull(text); }

    public static TextBlock of(String text) { return new TextBlock(text); }

    @Override public String toString() { return "TextBlock[redacted]"; }
}
