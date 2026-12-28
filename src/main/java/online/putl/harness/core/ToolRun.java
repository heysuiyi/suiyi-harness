package online.putl.harness.core;

/** Shared by the serial stages of one run only. Budgets are reserved before any dispatch. */
public final class ToolRun {
    public record Limits(int perTurn, int total) {
        public Limits {
            if (perTurn < 1 || total < 1) throw new IllegalArgumentException("Invalid call budget");
        }
    }

    private final Limits limits;
    private int remaining;

    public ToolRun(Limits limits) {
        this.limits = limits;
        remaining = limits.total();
    }

    int available() { return Math.min(limits.perTurn(), remaining); }
    int hint() { return limits.perTurn() == 1 ? -1 : available(); }

    void reserve(int count) {
        if (count > available()) throw new IllegalStateException("Call budget exceeded");
        remaining -= count;
    }
}
