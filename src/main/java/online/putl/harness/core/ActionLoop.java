package online.putl.harness.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Bounded decision/action kernel for native typed protocols and the model-facing AgentLoop.
 * The host selects an immutable operation key (for example resource, revision and range).
 * Keys use value equality within one run. Callbacks are synchronous and failures propagate.
 */
public final class ActionLoop {
    private ActionLoop() {}

    public enum Stop { REPEATED_ACTION, TURN_LIMIT }

    /** One-based decision number. Remaining includes this decision. */
    public record Turn<O>(int number, int remaining, List<O> observations) {
        public Turn {
            observations = List.copyOf(observations);
        }
    }

    public sealed interface Step<O, R> permits Invoke, Finish {}
    private record Invoke<O, R>(Object key, Supplier<O> action) implements Step<O, R> {}
    private record Finish<O, R>(R result) implements Step<O, R> {}

    /** Defer execution until the operation key has passed the duplicate check. */
    public static <O, R> Step<O, R> invoke(Object key, Supplier<O> action) {
        return new Invoke<>(Objects.requireNonNull(key), Objects.requireNonNull(action));
    }

    public static <O, R> Step<O, R> finish(R result) {
        return new Finish<>(Objects.requireNonNull(result));
    }

    public static <O, R> R run(int maxTurns, Function<Turn<O>, Step<O, R>> decide,
                               BiFunction<Stop, List<O>, R> onStop) {
        return run(maxTurns, new ArrayList<>(), decide, ignored -> {}, onStop);
    }

    // AgentLoop keeps completed observations even if its post-action checks abort the run.
    static <O, R> R run(int maxTurns, List<O> history, Function<Turn<O>, Step<O, R>> decide,
                        Consumer<O> afterAction, BiFunction<Stop, List<O>, R> onStop) {
        if (maxTurns < 1) throw new IllegalArgumentException("Expected a positive turn limit");
        Objects.requireNonNull(decide);
        Objects.requireNonNull(onStop);
        var seen = new HashSet<>();
        for (int i = 0; i < maxTurns; i++) {
            var turn = new Turn<>(i + 1, maxTurns - i, history);
            var step = Objects.requireNonNull(decide.apply(turn), "Missing decision");
            if (step instanceof Finish<O, R> finished) return finished.result();
            var invocation = (Invoke<O, R>) step;
            if (!seen.add(invocation.key())) return onStop.apply(Stop.REPEATED_ACTION, turn.observations());
            var observation = Objects.requireNonNull(invocation.action().get(), "Missing observation");
            history.add(observation);
            afterAction.accept(observation);
        }
        return onStop.apply(Stop.TURN_LIMIT, List.copyOf(history));
    }
}
