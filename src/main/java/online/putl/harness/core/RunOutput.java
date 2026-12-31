package online.putl.harness.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Run-local cancellation and delivery. No queue, accumulated transcript or replay. */
final class RunOutput implements BooleanSupplier, AutoCloseable {
    private volatile Thread owner = Thread.currentThread();
    private final UUID runId;
    private volatile BooleanSupplier cancelled;
    private Consumer<? super StreamDelta> receiver;
    private volatile RunResult.Status interruption;

    RunOutput(UUID runId, BooleanSupplier cancelled, Consumer<? super StreamDelta> receiver) {
        this.runId = runId;
        this.cancelled = cancelled;
        this.receiver = receiver;
    }

    @Override public boolean getAsBoolean() {
        Thread caller = owner;
        return caller == null || interruption != null || caller.isInterrupted() || Thread.currentThread().isInterrupted()
                || cancelled.getAsBoolean();
    }

    @Override public synchronized void close() {
        // A retained ModelRequest still holds this cancellation signal.
        receiver = null;
        owner = null;
        cancelled = () -> true;
    }

    boolean failed() { return interruption == RunResult.Status.RUNTIME_FAILED; }

    void check() {
        if (getAsBoolean()) throw new CancellationException();
    }

    Channel openModel(int turn) {
        return new Channel(text -> deliver(turn, StreamDelta.Source.MODEL, text, OptionalInt.empty()));
    }

    // Attempt.report already serializes callbacks and detaches them at tool completion.
    void tool(int turn, int index, String text) {
        if (receiver != null) deliver(turn, StreamDelta.Source.TOOL, text, OptionalInt.of(index));
    }

    private synchronized void deliver(int turn, StreamDelta.Source source, String text, OptionalInt index) {
        if (interruption != null) throw new CancellationException();
        Objects.requireNonNull(text, "Missing stream delta");
        try {
            check();
            if (!text.isEmpty() && receiver != null) receiver.accept(new StreamDelta(runId, turn, source, text, index));
            check();
        } catch (CancellationException stopped) {
            interruption = RunResult.Status.CANCELLED;
            throw new CancellationException("Output cancelled");
        } catch (RuntimeException failure) {
            // Interrupt the producer without giving it receiver details. Even a swallowed exception must stop the run.
            interruption = RunResult.Status.RUNTIME_FAILED;
            throw new CancellationException("Output delivery failed");
        }
    }

    /** Close waits for an in-flight callback and detaches the receiver from any retained channel. */
    static final class Channel implements Consumer<String>, AutoCloseable {
        private Consumer<String> sink;

        private Channel(Consumer<String> sink) { this.sink = sink; }

        @Override public synchronized void accept(String text) {
            if (sink != null) sink.accept(text);
        }

        @Override public synchronized void close() { sink = null; }
    }
}
