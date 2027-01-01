package online.putl.harness.call;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

/** Runs once, publishes one terminal event and retains the outcome for all callers. */
public abstract class AbstractCall<E, R> implements Call<E, R> {
    private final Object state = new Object();
    private Thread delivering;
    private final ThreadLocal<Boolean> inside = new ThreadLocal<>();
    private final List<Consumer<? super E>> listeners = new ArrayList<>();
    private final List<Runnable> hooks = new ArrayList<>();
    private FutureTask<R> task;
    private boolean finished;
    private volatile RuntimeException stop;

    protected abstract R execute();
    protected abstract E completed(R result);
    protected abstract E failed(RuntimeException error);

    @Override public Call<E, R> onEvent(Consumer<? super E> listener) {
        configure(() -> listeners.add(Objects.requireNonNull(listener)));
        return this;
    }

    /** Freeze per-call options and listeners together at the first result(). */
    protected final void configure(Runnable change) {
        synchronized (state) {
            if (task != null) throw new IllegalStateException("Call already started");
            change.run();
        }
    }

    @Override public final R result() {
        if (inside.get() != null) throw new IllegalStateException("Cannot await this call from its own callback");
        boolean first;
        synchronized (state) {
            first = task == null;
            if (first) task = new FutureTask<>(this::invoke);
        }
        if (first) guarded(task);
        try {
            return task.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Interrupted while waiting for call");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException error) throw error;
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException(failure.getCause());
        }
    }

    private R invoke() {
        R value = null;
        RuntimeException failure = null;
        try {
            if (!isCancelled()) value = Objects.requireNonNull(execute(), "Missing call result");
        } catch (CancellationException cancelled) {
            abort(cancelled);
        } catch (RuntimeException error) {
            failure = error;
        } finally {
            synchronized (state) {
                awaitDelivery(true);
                finished = true;
                hooks.clear();
            }
        }
        if (stop != null) failure = stop;
        E terminal = failure == null ? completed(value) : failed(failure);
        for (var listener : listeners) {
            try {
                listener.accept(terminal);
            } catch (RuntimeException ignored) {
                // A terminal observer cannot change the outcome or silence other observers.
            }
        }
        listeners.clear();
        if (failure != null) throw failure;
        return value;
    }

    /** Publish progress only. The return value of execute() determines the completion event. */
    protected final void emit(E event) {
        publish(sink -> sink.accept(event));
    }

    /** Serialize a producer transition and its events without holding a monitor across external code. */
    protected final void publish(Consumer<Consumer<E>> transition) {
        synchronized (state) {
            if (delivering == Thread.currentThread()) throw new IllegalStateException("Recursive event delivery");
            awaitDelivery(false);
            if (task == null || finished) return;
            if (isCancelled()) throw new CancellationException();
            delivering = Thread.currentThread();
        }
        try {
            transition.accept(this::deliver);
        } finally {
            synchronized (state) {
                delivering = null;
                state.notifyAll();
            }
        }
    }

    // Cancellation releases waiting SDK callbacks immediately. Only settlement waits for the active one.
    private void awaitDelivery(boolean settling) {
        boolean interrupted = false;
        while (delivering != null && (settling || !isCancelled())) {
            try {
                state.wait();
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void deliver(E event) {
        if (isCancelled()) throw new CancellationException();
        for (var listener : listeners) {
            try {
                guarded(() -> listener.accept(event));
            } catch (RuntimeException failure) {
                // Retain the cause for the caller. Never leak listener details to the producer.
                abort(new IllegalStateException("Event delivery failed", failure));
            }
            if (isCancelled()) throw new CancellationException();
        }
    }

    @Override public final void cancel() {
        abort(new CancellationException("Call cancelled"));
    }

    protected final boolean isCancelled() { return stop != null; }

    /** A producer sees cancellation in both cases. The caller can distinguish delivery failure. */
    protected final boolean abortedByFailure() { return stop != null && !(stop instanceof CancellationException); }

    protected interface Registration extends AutoCloseable {
        @Override void close();
    }

    /** Register cleanup for a blocking resource. Close the registration when the resource is released. */
    protected final Registration onCancel(Runnable action) {
        Runnable hook = action::run;
        synchronized (state) {
            if (!isCancelled()) {
                if (finished) return () -> {};
                hooks.add(hook);
                return () -> { synchronized (state) { hooks.remove(hook); } };
            }
        }
        cleanup(hook);
        return () -> {};
    }

    /** Retain a fatal callback failure even if an upstream SDK catches the exception. */
    protected final void abort(RuntimeException reason) {
        Objects.requireNonNull(reason);
        List<Runnable> pending;
        synchronized (state) {
            if (finished || isCancelled()) return;
            stop = reason;
            state.notifyAll();
            pending = List.copyOf(hooks);
            hooks.clear();
        }
        pending.forEach(this::cleanup);
    }

    private void cleanup(Runnable hook) {
        try {
            guarded(hook);
        } catch (RuntimeException ignored) {
            // A broken cleanup must not prevent cancellation of the remaining resources.
        }
    }

    // Producers may deliver events or receive cancellation on a different thread.
    private void guarded(Runnable action) {
        if (inside.get() != null) {
            action.run();
            return;
        }
        inside.set(true);
        try {
            action.run();
        } finally {
            inside.remove();
        }
    }
}
