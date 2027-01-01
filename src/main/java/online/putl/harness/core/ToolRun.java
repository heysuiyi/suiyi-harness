package online.putl.harness.core;

import online.putl.harness.client.TurnBudget;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Shared by the serial stages of one run only. Budgets are reserved before any dispatch. */
public final class ToolRun implements AutoCloseable {
    public record Limits(int perTurn, int total, int conflictReplans, int concurrency) {
        public Limits {
            if (concurrency < 1) throw new IllegalArgumentException("Invalid concurrency");
            if (perTurn < 1 || total < 1 || conflictReplans < 0) throw new IllegalArgumentException("Invalid call budget");
        }
    }

    private final Limits limits;
    private int remaining;
    private int replans;
    private ExecutorService workers;

    public ToolRun(Limits limits) {
        this.limits = limits;
        remaining = limits.total();
        replans = limits.conflictReplans();
    }

    void restore(PausedTurn paused) {
        remaining = Math.min(remaining, paused.remainingCalls());
        replans = Math.min(replans, paused.remainingReplans());
    }

    int remaining() { return remaining; }
    int replans() { return replans; }

    int available() { return Math.min(limits.perTurn(), remaining); }
    TurnBudget snapshot(int turns) { return new TurnBudget(turns, remaining, available()); }
    int concurrency() { return limits.concurrency(); }

    void submit(Runnable work) {
        if (workers == null) workers = Executors.newFixedThreadPool(Math.min(limits.perTurn(), limits.concurrency()));
        workers.execute(work);
    }

    @Override public void close() {
        if (workers == null) return;
        workers.shutdown();
        boolean interrupted = false;
        while (!workers.isTerminated()) {
            try {
                workers.awaitTermination(1, TimeUnit.DAYS);
            } catch (InterruptedException stop) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
    int hint() { return limits.perTurn() == 1 ? -1 : available(); }

    boolean allowReplan() {
        if (replans == 0) return false;
        replans--;
        return true;
    }

    void reserve(int count) {
        if (count > available()) throw new IllegalStateException("Call budget exceeded");
        remaining -= count;
    }
}
