package online.putl.harness.model.content;

/** A user or tool may supply data but cannot request tool execution. */
public sealed interface DataBlock extends ContentBlock permits TextBlock, ImageBlock {}
