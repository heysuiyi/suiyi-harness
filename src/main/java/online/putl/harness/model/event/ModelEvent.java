package online.putl.harness.model.event;

import online.putl.harness.model.content.AssistantBlock;
import online.putl.harness.model.content.TextBlock;
import online.putl.harness.model.content.ToolCallBlock;
import online.putl.harness.model.message.AssistantMessage;

import java.util.Objects;

/** Typed observations of one generation. Only the client publishes lifecycle events. */
public sealed interface ModelEvent permits ModelDelta, ModelEvent.Started, ModelEvent.Completed, ModelEvent.Failed {
    record Started() implements ModelEvent {}

    enum BlockType {
        TEXT, REASONING_SUMMARY, TOOL_CALL;

        static BlockType of(AssistantBlock block) {
            if (block instanceof TextBlock) return TEXT;
            if (block instanceof ToolCallBlock) return TOOL_CALL;
            return REASONING_SUMMARY;
        }
    }

    record BlockStarted(int index, BlockType type) implements ModelDelta {
        public BlockStarted { checkIndex(index); Objects.requireNonNull(type); }
    }

    record TextDelta(int index, String delta) implements ModelDelta {
        public TextDelta { checkIndex(index); Objects.requireNonNull(delta); }
        @Override public BlockType type() { return BlockType.TEXT; }
        @Override public String toString() { return "TextDelta[index=" + index + "]"; }
    }

    record ReasoningSummaryDelta(int index, String delta) implements ModelDelta {
        public ReasoningSummaryDelta { checkIndex(index); Objects.requireNonNull(delta); }
        @Override public BlockType type() { return BlockType.REASONING_SUMMARY; }
        @Override public String toString() { return "ReasoningSummaryDelta[index=" + index + "]"; }
    }

    /** An unparsed fragment. It cannot be dispatched to a tool. */
    record ToolArgumentsDelta(int index, String delta) implements ModelDelta {
        public ToolArgumentsDelta { checkIndex(index); Objects.requireNonNull(delta); }
        @Override public BlockType type() { return BlockType.TOOL_CALL; }
        @Override public String toString() { return "ToolArgumentsDelta[index=" + index + "]"; }
    }

    record BlockCompleted(int index, AssistantBlock block) implements ModelDelta {
        public BlockCompleted { checkIndex(index); Objects.requireNonNull(block); }
        @Override public BlockType type() { return BlockType.of(block); }
    }

    /** The adapter returned a message. Its stop reason describes the model outcome. */
    record Completed(AssistantMessage message) implements ModelEvent {
        public Completed { Objects.requireNonNull(message); }
    }

    enum Failure { CANCELLED, MODEL, LISTENER }

    /** No terminal message is available. The exception is available to the caller of result(). */
    record Failed(Failure reason) implements ModelEvent {
        public Failed { Objects.requireNonNull(reason); }
    }

    private static void checkIndex(int index) {
        if (index < 0) throw new IllegalArgumentException("Negative content index");
    }
}
