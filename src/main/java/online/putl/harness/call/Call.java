package online.putl.harness.call;

import java.util.function.Consumer;

/** One lazy invocation. The first result() runs it on the calling thread. */
public interface Call<E, R> {
    /**
     * Register before the first result(). Delivery is synchronous in registration order, without replay.
     * A listener failure during progress stops the call. Terminal notifications cannot reverse the outcome.
     */
    Call<E, R> onEvent(Consumer<? super E> listener);

    /** Concurrent and repeated callers share the same result or failure. Do not await a call from its callbacks. */
    R result();

    /**
     * Request cancellation without starting the call. The producer may need time to release its resources.
     * A pre-cancelled call reports cancellation on its first result(). A settled call is unaffected.
     */
    void cancel();
}
