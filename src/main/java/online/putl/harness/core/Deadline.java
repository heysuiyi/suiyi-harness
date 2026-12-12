package online.putl.harness.core;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** A monotonic, cooperative cancellation signal shared by all stages of one run. */
public final class Deadline implements BooleanSupplier {
    private final LongSupplier clock;
    private final long started;
    private final long timeout;

    /** Starts immediately. Zero means already expired. */
    public static Deadline after(Duration duration) {
        return new Deadline(duration, System::nanoTime);
    }

    Deadline(Duration duration, LongSupplier clock) {
        if (duration.isNegative()) throw new IllegalArgumentException("Negative duration");
        try {
            timeout = duration.toNanos();
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Duration exceeds nanosecond range", overflow);
        }
        this.clock = clock;
        started = clock.getAsLong();
    }

    @Override
    public boolean getAsBoolean() {
        return clock.getAsLong() - started >= timeout;
    }

    /** For host I/O timeouts. Do not start work if the remaining time is zero. */
    public Duration remaining() {
        return Duration.ofNanos(Math.max(0, timeout - (clock.getAsLong() - started)));
    }
}
