package online.putl.harness.model.event;

/** Progress for a zero-based index in the final assistant content. Blocks may interleave. */
public sealed interface ModelDelta extends ModelEvent permits ModelEvent.BlockStarted, ModelEvent.TextDelta,
        ModelEvent.ReasoningSummaryDelta, ModelEvent.ToolArgumentsDelta, ModelEvent.BlockCompleted {
    int index();
    BlockType type();
}
