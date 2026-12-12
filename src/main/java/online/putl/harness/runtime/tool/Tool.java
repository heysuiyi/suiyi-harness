package online.putl.harness.runtime.tool;

import online.putl.harness.Role;
import online.putl.harness.runtime.observation.Observation.Output;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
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

    public record Invocation(Role role, Call call, BooleanSupplier cancelled) {}

    /** One synchronous dispatch. Mark immediately before the handler may produce side effects. */
    public static final class Attempt {
        private boolean started;

        public void markStarted() { started = true; }
        public boolean started() { return started; }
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

    private static void validateName(String name) {
        if (!name.matches("[a-zA-Z0-9_.-]{1,128}")) throw new IllegalArgumentException("Invalid name");
    }
}
