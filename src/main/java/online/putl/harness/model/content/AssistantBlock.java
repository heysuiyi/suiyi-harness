package online.putl.harness.model.content;

/** One part of a model response. */
public sealed interface AssistantBlock extends ContentBlock permits TextBlock, ReasoningSummaryBlock, ToolCallBlock {}
