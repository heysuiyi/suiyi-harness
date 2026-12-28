package online.putl.harness.core;

import java.util.Objects;
import java.util.OptionalInt;
import java.util.UUID;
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

    @Override
    public boolean getAsBoolean() {
        Thread caller = owner;
        return caller == null || interruption != null || caller.isInterrupted() || Thread.currentThread().isInterrupted()
                || cancelled.getAsBoolean();
    }

    @Override
    public synchronized void close() {
        // A retained ModelRequest still holds this cancellation signal.
        receiver = null;
        owner = null;
        cancelled = () -> true;
    }

    boolean failed() {
        return interruption == RunResult.Status.RUNTIME_FAILED;
    }

    boolean enabled() {
        return receiver != null;
    }

    Channel open(int turn, StreamDelta.Source source) {
        return new Channel(this, turn, source, source == StreamDelta.Source.MODEL ? OptionalInt.empty() : OptionalInt.of(0));
    }

    Channel openTool(int turn, int index) {
        return new Channel(this, turn, StreamDelta.Source.TOOL, OptionalInt.of(index));
    }

    private synchronized void deliver(int turn, StreamDelta.Source source, String text, OptionalInt index) {
        if (interruption != null) throw new CancellationException();
        Objects.requireNonNull(text, "Missing stream delta");
        try {
            if (getAsBoolean()) throw new CancellationException();
            if (!text.isEmpty() && receiver != null) receiver.accept(new StreamDelta(runId, turn, source, text, index));
            if (getAsBoolean()) throw new CancellationException();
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
        private RunOutput output;
        private final int turn;
        private final StreamDelta.Source source;
        private final OptionalInt index;

        private Channel(RunOutput output, int turn, StreamDelta.Source source, OptionalInt index) {
            this.index = index;
            this.output = output;
            this.turn = turn;
            this.source = source;
        }

        @Override
        public synchronized void accept(String text) {
            if (output != null) output.deliver(turn, source, text, index);
        }

        @Override
        public synchronized void close() {
            output = null;
        }
    }
}
