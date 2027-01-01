package online.putl.harness.core;

import online.putl.harness.call.AbstractCall;
import online.putl.harness.model.ModelCall;
import online.putl.harness.model.ModelRef;
import online.putl.harness.model.GenerationOptions;
import online.putl.harness.model.message.AssistantMessage;
import online.putl.harness.model.message.Message;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Function;

/** A single lazy submission. Its private events are separate from payload-free RunEvent diagnostics. */
public final class RunCall extends AbstractCall<RunCall.Event, RunResult> {
    public sealed interface Event permits Progress, MessageAdded, TurnStarted, TurnFinished, Completed, Failed {}
    public record TurnStarted(int turn) implements Event {}
    public record TurnFinished(int turn, Optional<RunResult.Status> status) implements Event {}
    public record Progress(StreamDelta delta) implements Event {}
    public record MessageAdded(Message message) implements Event {}
    public record Completed(RunResult result) implements Event {
        @Override public String toString() { return "Completed[status=" + result.status() + "]"; }
    }
    public record Failed(boolean cancelled) implements Event {}

    private volatile Function<RunCall, RunResult> body;
    private final List<Message> messages = new ArrayList<>();
    private final Queue<String> steering = new ConcurrentLinkedQueue<>();
    private final Queue<String> followUps = new ConcurrentLinkedQueue<>();
    private List<String> skills = List.of();
    private String approvalMode;
    private ModelRef model;
    private GenerationOptions options;

    public RunCall(Function<RunCall, RunResult> body) {
        this.body = Objects.requireNonNull(body);
    }

    /** Deliver after the current tool batch, before the next model request. */
    public RunCall steer(String message) { return enqueue(steering, message); }

    /** Deliver after a normal assistant answer. Never bypasses turn or authorization limits. */
    public RunCall followUp(String message) { return enqueue(followUps, message); }

    private RunCall enqueue(Queue<String> queue, String message) {
        if (message.isBlank()) throw new IllegalArgumentException("Empty queued message");
        if (isCancelled() || body == null) throw new IllegalStateException("Call closed");
        queue.add(message);
        return this;
    }

    String steerNext() { return steering.poll(); }
    String followUpNext() { return followUps.poll(); }

    void turnStarted(int turn) { emit(new TurnStarted(turn)); }
    void turnFinished(int turn, RunResult result) {
        if (!isCancelled()) emit(new TurnFinished(turn, Optional.ofNullable(result).map(RunResult::status)));
    }

    /** Override the route only for this submission. */
    public RunCall model(ModelRef value) {
        configure(() -> model = Objects.requireNonNull(value));
        return this;
    }

    public RunCall options(GenerationOptions value) {
        configure(() -> options = Objects.requireNonNull(value));
        return this;
    }

    Optional<ModelRef> model() { return Optional.ofNullable(model); }
    Optional<GenerationOptions> options() { return Optional.ofNullable(options); }

    public RunCall skills(String... names) {
        configure(() -> skills = List.of(names));
        return this;
    }

    public RunCall approvalMode(String id) {
        configure(() -> approvalMode = Objects.requireNonNullElse(id, ""));
        return this;
    }

    public List<String> initialSkills() { return skills; }
    public Optional<String> approvalMode() { return Optional.ofNullable(approvalMode); }

    @Override public RunCall onEvent(Consumer<? super Event> listener) {
        super.onEvent(listener);
        return this;
    }

    public RunCall onProgress(Consumer<? super StreamDelta> listener) {
        Objects.requireNonNull(listener);
        return onEvent(event -> {
            if (event instanceof Progress progress) listener.accept(progress.delta());
        });
    }

    /** Only actual answer deltas, never tool progress or a synthetic copy of the final answer. */
    public RunCall onText(Consumer<? super String> listener) {
        Objects.requireNonNull(listener);
        return onProgress(delta -> {
            if (delta.source() == StreamDelta.Source.MODEL) listener.accept(delta.text());
        });
    }

    public List<Message> messages() {
        synchronized (messages) { return List.copyOf(messages); }
    }

    // All handlers have already returned. A broken observer must not erase a sibling's receipt.
    void appendAll(List<? extends Message> batch) {
        synchronized (messages) { messages.addAll(batch); }
        for (var message : batch) {
            if (isCancelled()) return;
            emit(new MessageAdded(message));
        }
    }

    void progress(StreamDelta delta) { emit(new Progress(delta)); }
    boolean cancelled() { return isCancelled(); }
    boolean listenerFailed() { return abortedByFailure(); }

    AssistantMessage generate(ModelCall model) {
        try (var ignored = onCancel(model::cancel)) {
            return model.result();
        }
    }

    @Override protected RunResult execute() {
        try {
            return body.apply(this).withMessages(messages());
        } finally {
            body = null;
        }
    }

    @Override protected Event completed(RunResult result) { return new Completed(result); }
    @Override protected Event failed(RuntimeException error) { return new Failed(error instanceof CancellationException); }
}
