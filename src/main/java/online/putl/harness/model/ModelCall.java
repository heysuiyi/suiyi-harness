package online.putl.harness.model;

import online.putl.harness.call.AbstractCall;
import online.putl.harness.model.event.ModelDelta;
import online.putl.harness.model.event.ModelEvent;
import online.putl.harness.model.event.ModelEvent.*;
import online.putl.harness.model.message.AssistantMessage;
import online.putl.harness.model.message.StopReason;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/** A lazy generation. The result and Completed event share the same immutable message. */
public final class ModelCall extends AbstractCall<ModelEvent, AssistantMessage> {
    private final ModelAdapter adapter;
    private final ModelRequest request;

    ModelCall(ModelAdapter adapter, ModelRequest request) {
        this.adapter = adapter;
        this.request = request;
    }

    @Override public ModelCall onEvent(Consumer<? super ModelEvent> listener) {
        super.onEvent(listener);
        return this;
    }

    /** Listen only to actual text increments. Summaries, tool data and final text are never echoed. */
    public ModelCall onText(Consumer<? super String> listener) {
        Objects.requireNonNull(listener);
        return onEvent(event -> {
            if (event instanceof TextDelta text) listener.accept(text.delta());
        });
    }

    @Override protected AssistantMessage execute() {
        emit(new Started());
        var output = new Output();
        try {
            var message = Objects.requireNonNull(adapter.generate(request, output), "Missing assistant message");
            output.finish(message);
            return message;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Model generation interrupted");
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception failure) {
            throw new ModelException(failure);
        } finally {
            output.close();
        }
    }

    @Override protected ModelEvent completed(AssistantMessage message) { return new Completed(message); }

    @Override protected ModelEvent failed(RuntimeException error) {
        if (error instanceof CancellationException) return new Failed(Failure.CANCELLED);
        return new Failed(error instanceof ModelException ? Failure.MODEL : Failure.LISTENER);
    }

    // Retain only the type and an optional explicit completion per streamed block, never all fragments.
    private final class Output implements ModelOutput {
        private final Map<Integer, BlockType> types = new TreeMap<>();
        private final Map<Integer, BlockCompleted> completed = new HashMap<>();
        private volatile boolean closed;

        @Override public void emit(ModelDelta delta) {
            if (closed) throw new IllegalStateException("Model output closed");
            publish(sink -> update(delta, sink));
        }

        private void update(ModelDelta delta, Consumer<ModelEvent> sink) {
            if (closed) throw new IllegalStateException("Model output closed");
            if (delta == null) throw invalid("Missing block update");
            int index = delta.index();
            var previous = types.putIfAbsent(index, delta.type());
            if (previous != null && (previous != delta.type() || delta instanceof BlockStarted
                    || completed.containsKey(index))) {
                throw invalid("Invalid block transition");
            }
            if (previous == null && !(delta instanceof BlockStarted)) {
                sink.accept(new BlockStarted(index, delta.type()));
            }
            if (delta instanceof BlockCompleted end) completed.put(index, end);
            sink.accept(delta);
        }

        private IllegalArgumentException invalid(String reason) {
            var failure = new IllegalArgumentException(reason);
            abort(new ModelException(failure));
            return failure;
        }

        void finish(AssistantMessage message) {
            closed = true;
            publish(sink -> completeBlocks(message, sink));
        }

        private void completeBlocks(AssistantMessage message, Consumer<ModelEvent> sink) {
            for (var entry : types.entrySet()) {
                int index = entry.getKey();
                if (index >= message.content().size()) {
                    if (message.stopReason() == StopReason.STOP || message.stopReason() == StopReason.TOOL_USE
                            || completed.containsKey(index)) {
                        throw new IllegalArgumentException("Streamed block missing in response");
                    }
                    continue;
                }
                var end = new BlockCompleted(index, message.content().get(index));
                var previous = completed.get(index);
                if (end.type() != entry.getValue() || (previous != null && !end.equals(previous))) {
                    throw new IllegalArgumentException("Streamed block does not match response");
                }
                if (previous == null) sink.accept(end);
            }
        }

        void close() { closed = true; }
        @Override public boolean isCancelled() { return ModelCall.this.isCancelled(); }
        @Override public AutoCloseable onCancel(Runnable action) { return ModelCall.this.onCancel(action); }
    }
}
