package online.putl.harness.model.message;

/** A message in a model conversation. Business-only entries are projected separately. */
public sealed interface Message permits SystemMessage, UserMessage, AssistantMessage, ToolResultMessage {}
