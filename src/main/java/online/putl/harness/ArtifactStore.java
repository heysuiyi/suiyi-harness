package online.putl.harness;

import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Map;

/** Versioned stage outputs. Only the host has access to the full snapshot. */
public final class ArtifactStore {
    public record Snapshot(long version, Map<String, String> artifacts) {
        public Snapshot {
            if (version < 0) throw new IllegalArgumentException("Invalid artifact version");
            artifacts = Map.copyOf(artifacts);
        }
    }

    private Snapshot state;

    public ArtifactStore(Map<String, String> initial) {
        state = new Snapshot(0, initial);
    }

    ArtifactStore(Snapshot saved) { state = saved; }

    /** Full snapshot for the trusted host, including private artifacts. */
    public synchronized Snapshot snapshot() {
        return state;
    }

    synchronized Snapshot view(Role role) {
        if (state.artifacts().isEmpty()) return state;
        var visible = new HashMap<>(state.artifacts());
        visible.keySet().retainAll(role.readable());
        return new Snapshot(state.version(), visible);
    }

    synchronized void checkVersion(long expected) {
        if (state.version() != expected) throw new ConcurrentModificationException("Refresh context before retrying");
    }

    public synchronized long commit(long expected, Role role, Map<String, String> changes) {
        checkVersion(expected);
        if (!role.writable().containsAll(changes.keySet())) throw new SecurityException("Artifact write denied");
        if (changes.isEmpty()) return expected;
        var next = new HashMap<>(state.artifacts());
        next.putAll(changes);
        state = new Snapshot(Math.incrementExact(expected), next);
        return state.version();
    }
}
