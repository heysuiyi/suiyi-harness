package online.putl.harness.core;

/** Shared by the serial stages of one run only. Budgets are reserved before any dispatch. */
public final class ToolRun {
    public record Limits(int perTurn, int total, int conflictReplans) {
        public Limits {
            if (perTurn < 1 || total < 1 || conflictReplans < 0) throw new IllegalArgumentException("Invalid call budget");
        }
    }

    private final Limits limits;
    private int remaining;
    private int replans;

    public ToolRun(Limits limits) {
        this.limits = limits;
        remaining = limits.total();
        replans = limits.conflictReplans();
    }

    int available() { return Math.min(limits.perTurn(), remaining); }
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
