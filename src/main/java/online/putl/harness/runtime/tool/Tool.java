package online.putl.harness.runtime.tool;

import online.putl.harness.Role;
import online.putl.harness.client.Decision;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.Observation.Output;
import online.putl.harness.runtime.observation.Observation.Status;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.*;
import java.util.regex.Pattern;

/**
 * Immutable operation. The host owns resource authorization and any external side effects.
 * @param <T> private command attached to each call, or {@link Void} for public arguments alone
 */
public final class Tool<T> {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_.-]{1,128}");
    private final Spec spec;
    private final Predicate<Invocation> authorize;
    private final Handler handler;
    private final ExecutionMode mode;

    private Tool(Spec spec, Predicate<Invocation> authorize, Handler handler, ExecutionMode mode) {
        this.spec = Objects.requireNonNull(spec);
        this.authorize = Objects.requireNonNull(authorize);
        this.handler = Objects.requireNonNull(handler);
        this.mode = Objects.requireNonNull(mode);
    }

    public Spec spec() { return spec; }
    public Predicate<Invocation> authorize() { return authorize; }
    public Handler handler() { return handler; }
    public ExecutionMode mode() { return mode; }

    public Tool<T> withMode(ExecutionMode mode) {
        return this.mode == mode ? this : new Tool<>(spec, authorize, handler, mode);
    }

    @Override public boolean equals(Object other) {
        return this == other || other instanceof Tool<?> tool && spec.equals(tool.spec)
                && authorize.equals(tool.authorize) && handler.equals(tool.handler) && mode == tool.mode;
    }

    @Override public int hashCode() { return Objects.hash(spec, authorize, handler, mode); }

    @Override public String toString() {
        return "Tool[spec=" + spec + ", authorize=" + authorize + ", handler=" + handler + ", mode=" + mode + "]";
    }

    // The same fields are rendered on every subsequent turn. Sort once and reject nulls on entry.
    private static Map<String, String> fields(Map<String, String> source) {
        var copy = Map.copyOf(source);
        return copy.size() < 2 ? copy : Collections.unmodifiableMap(new TreeMap<>(copy));
    }

    /** Each named input is a required string. */
    public record Spec(String name, String description, Map<String, String> parameters) {
        public Spec {
            validateName(name);
            if (description.isBlank()) throw new IllegalArgumentException("Missing tool description");
            parameters = fields(parameters);
            parameters.keySet().forEach(Tool::validateName);
        }

        public String describe() { return name + " " + description + " " + parameters; }
    }

    public record Call(String id, String name, Map<String, String> arguments) {
        public Call {
            if (id.isBlank() || id.length() > 256) throw new IllegalArgumentException("Invalid call id");
            validateName(name);
            arguments = fields(arguments);
        }
    }

    /** A target is pinned by the host before the decision. It never comes from the model's arguments. */
    public record Invocation(Role role, Call call, BooleanSupplier cancelled, Optional<String> target) {
        public Invocation { Objects.requireNonNull(target); }
    }

    /** A handler may return a visible exchange, end the stage, or hand control back to the host. */
    public static final class Result {
        private static final Output EMPTY = new Output("");
        private final Status status;
        private final Output output;
        private final Decision.Finish completion;
        private final String reference;

        private Result(Status status, Output output, Decision.Finish completion, String reference) {
            this.status = status;
            this.output = output;
            this.completion = completion;
            this.reference = reference;
        }

        public static Result next(Output output) {
            return new Result(Status.SUCCESS, Objects.requireNonNull(output), null, null);
        }

        public static Result complete(Decision.Finish completion) {
            return new Result(Status.SUCCESS, EMPTY, Objects.requireNonNull(completion), null);
        }

        public static Result pause(String reference) {
            if (reference.isBlank()) throw new IllegalArgumentException("Missing host reference");
            return new Result(Status.SUCCESS, EMPTY, null, reference);
        }

        /** Only for an authorized, known mismatch where the requested change did not take effect. */
        public static Result conflict(String safeMessage) {
            if (safeMessage.isBlank()) throw new IllegalArgumentException("Conflict requires a safe message");
            return new Result(Status.CONFLICT, new Output(safeMessage), null, null);
        }

        public static Result denied() {
            return new Result(Status.DENIED, new Output("Tool call denied"), null, null);
        }

        public Status status() { return status; }
        Output output() { return output; }
        public Optional<Decision.Finish> completion() { return Optional.ofNullable(completion); }
        public Optional<String> pauseReference() { return Optional.ofNullable(reference); }
    }

    @FunctionalInterface
    public interface Responder extends Handler {
        Result respond(Invocation invocation, Consumer<String> progress) throws Exception;

        @Override default String execute(Invocation invocation) {
            throw new IllegalStateException("Dispatch this handler through the registry");
        }
    }

    @FunctionalInterface
    public interface BoundResponder<T> {
        Result respond(Invocation invocation, T input, Consumer<String> progress) throws Exception;
    }

    /** A tool that returns text or a reader's observation. */
    public static Tool<Void> of(Spec spec, Predicate<Invocation> authorize, Handler handler) {
        if (handler instanceof Binding<?>) throw new IllegalArgumentException("Use bound for private commands");
        return new Tool<>(spec, authorize, handler, ExecutionMode.SINGLE);
    }

    /** A tool that can report progress and return a structured result. */
    public static Tool<Void> of(Spec spec, Predicate<Invocation> authorize, Responder handler) {
        return new Tool<>(spec, authorize, handler, ExecutionMode.SINGLE);
    }

    /** The private input is validated before authorization. Supply an immutable snapshot. */
    public static <T> Tool<T> bound(Spec spec, Class<T> type, Predicate<T> valid,
                                   BiPredicate<Invocation, T> authorize, BoundResponder<T> handler) {
        if (type == Void.class || type.isPrimitive()) throw new IllegalArgumentException("Expected a command type");
        return new Tool<>(spec, i -> true, new Binding<>(type, valid, authorize, handler), ExecutionMode.SINGLE);
    }

    Tool<?> bind(Object input) {
        if (handler instanceof Binding<?> binding) return binding.bind(this, input);
        return input == null ? this : null;
    }

    private record Binding<T>(Class<T> type, Predicate<T> valid, BiPredicate<Invocation, T> authorize,
                              BoundResponder<T> handler) implements Handler {
        Binding {
            Objects.requireNonNull(type);
            Objects.requireNonNull(valid);
            Objects.requireNonNull(authorize);
            Objects.requireNonNull(handler);
        }

        Tool<Void> bind(Tool<?> tool, Object input) {
            if (!type.isInstance(input)) return null;
            T value = type.cast(input);
            if (!valid.test(value)) return null;
            return of(tool.spec(), tool.authorize().and(i -> authorize.test(i, value)),
                    (i, progress) -> handler.respond(i, value, progress));
        }

        @Override public String execute(Invocation invocation) {
            throw new IllegalStateException("Private input required");
        }
    }

    /** One synchronous dispatch. Mark immediately before the handler may produce side effects. */
    public static final class Attempt implements AutoCloseable {
        private Consumer<String> progress;
        private Object input;
        private Result result;
        private Exception failure;
        private boolean started;

        public Attempt() { this(ignored -> {}); }
        public Attempt(Consumer<String> progress) { this(progress, null); }

        public Attempt(Consumer<String> progress, Object input) {
            this.progress = Objects.requireNonNull(progress);
            this.input = input;
        }

        Object input() { return input; }

        Observation invoke(Handler handler, Invocation invocation, int turn, long version) throws Exception {
            markStarted();
            if (handler instanceof Responder responder) {
                var response = responder.respond(invocation, this::report);
                result = response;
                return new Observation(turn, version, invocation.call(), response.status(),
                        response.output().text(), response.output().evidence());
            }
            var output = handler instanceof StreamingHandler streaming
                    ? streaming.stream(invocation, this::report) : handler.output(invocation);
            return new Observation(turn, version, invocation.call(), Status.SUCCESS, output.text(), output.evidence());
        }

        void failed(Exception error) { failure = error; }

        /** Detach private returns from any retained progress callback. */
        public Optional<Result> takeResult() {
            var returned = result;
            result = null;
            return Optional.ofNullable(returned);
        }

        public Optional<Exception> takeFailure() {
            var error = failure;
            failure = null;
            return Optional.ofNullable(error);
        }

        public synchronized void markStarted() {
            if (started || progress == null) throw new IllegalStateException("Attempt already used or closed");
            started = true;
        }
        public synchronized boolean started() { return started; }

        /** Explicit host-facing updates only. The final output is returned separately. */
        public synchronized void report(String text) {
            if (progress == null) return;
            if (!started) throw new IllegalStateException("Tool has not started");
            Objects.requireNonNull(text);
            try {
                progress.accept(text);
            } catch (RuntimeException failure) {
                // A disconnected receiver is not a tool failure. Never forward its details to the handler.
                progress = null;
                throw new CancellationException("Tool progress stopped");
            }
        }

        @Override public synchronized void close() {
            progress = null;
            input = null;
        }
    }

    @FunctionalInterface
    public interface Handler {
        String execute(Invocation invocation) throws Exception;

        default Output output(Invocation invocation) throws Exception {
            return new Output(execute(invocation));
        }
    }

    /** A host reader can attach evidence without encoding it in model-controlled text. */
    @FunctionalInterface
    public interface Reader extends Handler {
        @Override Output output(Invocation invocation) throws Exception;

        @Override default String execute(Invocation invocation) throws Exception {
            return output(invocation).text();
        }
    }

    /** Publish optional progress while producing one authoritative observation. */
    @FunctionalInterface
    public interface StreamingHandler extends Reader {
        Output stream(Invocation invocation, Consumer<String> progress) throws Exception;

        @Override default Output output(Invocation invocation) throws Exception {
            return stream(invocation, ignored -> {});
        }
    }

    /** Validate a tool name or a reference to a tool without registering an implementation. */
    public static void validateName(String name) {
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("Invalid name");
    }
}
