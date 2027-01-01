package online.putl.harness.model.content;

/** A typed unit of message content. Ordering is significant. */
public sealed interface ContentBlock permits DataBlock, AssistantBlock {}
