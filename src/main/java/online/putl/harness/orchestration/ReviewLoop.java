package online.putl.harness.orchestration;

import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Generate a candidate, check its shape, then review it independently. */
public final class ReviewLoop {
    private ReviewLoop() {}

    /**
     * Both checks return empty on success or feedback for the next attempt.
     * The generator starts with (null, null). A failed precheck supplies (null, feedback),
     * while a rejected review supplies (candidate, feedback). Only the latest attempt is retained.
     * The precheck may handle null candidates. Exceptions abort the run without retry.
     *
     * @return the first approved candidate, or empty when the attempt budget is exhausted
     */
    public static <C, F> Optional<C> run(int maxAttempts, BiFunction<C, F, C> generate,
                                         Function<C, Optional<F>> precheck, Function<C, Optional<F>> review) {
        if (maxAttempts < 1) throw new IllegalArgumentException("Expected a positive attempt limit");
        C previous = null;
        F feedback = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            C candidate = generate.apply(previous, feedback);
            Optional<F> invalid = precheck.apply(candidate);
            if (invalid.isPresent()) {
                previous = null;
                feedback = invalid.get();
                continue;
            }
            Objects.requireNonNull(candidate, "Precheck passed a null candidate");
            Optional<F> rejected = review.apply(candidate);
            if (rejected.isEmpty()) return Optional.of(candidate);
            previous = candidate;
            feedback = rejected.get();
        }
        return Optional.empty();
    }
}
