package online.putl.harness.runtime.tool;

import online.putl.harness.Role;
import online.putl.harness.runtime.observation.Observation.Output;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** The host owns resource authorization and any external side effects. */
public record Tool(Spec spec, Predicate<Invocation> authorize, Handler handler) {
    public Tool {
        Objects.requireNonNull(spec);
        Objects.requireNonNull(authorize);
        Objects.requireNonNull(handler);
    }

    /** Each named input is a required string. */
    public record Spec(String name, String description, Map<String, String> parameters) {
        public Spec {
            validateName(name);
            if (description.isBlank()) throw new IllegalArgumentException("Missing tool description");
            parameters = Map.copyOf(parameters);
            parameters.keySet().forEach(Tool::validateName);
        }

        public String describe() {
            return name + " " + description + " " + new TreeMap<>(parameters);
        }
    }

    public record Call(String id, String name, Map<String, String> arguments) {
        public Call {
            if (id.isBlank() || id.length() > 256) throw new IllegalArgumentException("Invalid call id");
            validateName(name);
            arguments = Map.copyOf(arguments);
        }
    }

    /** A target is pinned by the host before the decision. It never comes from the model's arguments. */
    public record Invocation(Role role, Call call, BooleanSupplier cancelled, Optional<String> target) {
        public Invocation {
            Objects.requireNonNull(target);
        }

        public Invocation(Role role, Call call, BooleanSupplier cancelled) {
            this(role, call, cancelled, Optional.empty());
        }
    }

    /** One synchronous dispatch. Mark immediately before the handler may produce side effects. */
    public static final class Attempt implements AutoCloseable {
        private Consumer<String> progress;
        private boolean started;

        public Attempt() {
            this(ignored -> {});
        }

        public Attempt(Consumer<String> progress) {
            this.progress = Objects.requireNonNull(progress);
        }

        public synchronized void markStarted() { started = true; }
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

        @Override
        public synchronized void close() {
            progress = null;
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
        @Override
        Output output(Invocation invocation) throws Exception;

        @Override
        default String execute(Invocation invocation) throws Exception {
            return output(invocation).text();
        }
    }

    /** Publish optional progress while producing one authoritative observation. */
    @FunctionalInterface
    public interface StreamingHandler extends Reader {
        Output stream(Invocation invocation, Consumer<String> progress) throws Exception;

        @Override
        default Output output(Invocation invocation) throws Exception {
            return stream(invocation, ignored -> {});
        }
    }

    private static void validateName(String name) {
        if (!name.matches("[a-zA-Z0-9_.-]{1,128}")) throw new IllegalArgumentException("Invalid name");
    }
}
