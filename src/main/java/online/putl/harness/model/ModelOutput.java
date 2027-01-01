package online.putl.harness.model;

import online.putl.harness.model.event.ModelDelta;
import online.putl.harness.model.event.ModelEvent;

/** Adapter-side progress and cooperative cancellation, scoped to a single generate invocation. */
public interface ModelOutput {
    /** Deliver a block update synchronously. Finish all callbacks before returning from generate. */
    void emit(ModelDelta delta);

    /** Shortcut for a response beginning with a single text block. */
    default void text(String delta) { emit(new ModelEvent.TextDelta(0, delta)); }

    boolean isCancelled();

    /** Register an action to unblock transport I/O. Close the registration to remove it. */
    AutoCloseable onCancel(Runnable action);
}
