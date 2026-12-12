package online.putl.harness;

import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Map;

/** One shared goal, with atomic, versioned commits per workspace. */
public final class Workspace {
    public record Snapshot(long version, String goal, String rules, Map<String, String> artifacts) {
        public Snapshot {
            if (version < 0 || goal.isBlank() || rules == null) throw new IllegalArgumentException("Invalid snapshot");
            artifacts = Map.copyOf(artifacts);
        }
    }

    private Snapshot state;

    public Workspace(String goal, String rules, Map<String, String> initial) {
        this(new Snapshot(0, goal, rules, initial));
    }

    public Workspace(Snapshot saved) {
        state = java.util.Objects.requireNonNull(saved);
    }

    /** Full snapshot for the trusted host, including private artifacts. */
    public synchronized Snapshot snapshot() {
        return state;
    }

    synchronized Snapshot view(Role role) {
        var visible = new HashMap<>(state.artifacts());
        visible.keySet().retainAll(role.readable());
        return new Snapshot(state.version(), state.goal(), state.rules(), visible);
    }

    synchronized void checkVersion(long expected) {
        if (state.version() != expected) throw new ConcurrentModificationException("Refresh context before retrying");
    }

    synchronized long commit(long expected, Role role, Map<String, String> changes) {
        checkVersion(expected);
        if (!role.writable().containsAll(changes.keySet())) throw new SecurityException("Artifact write denied");
        if (changes.isEmpty()) return expected;
        var next = new HashMap<>(state.artifacts());
        next.putAll(changes);
        state = new Snapshot(Math.incrementExact(expected), state.goal(), state.rules(), next);
        return state.version();
    }
}
