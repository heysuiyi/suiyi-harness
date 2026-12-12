package online.putl.harness;

import java.util.Set;

/** Host-defined responsibilities and exact artifact permissions. */
public record Role(String id, String instructions, Set<String> readable, Set<String> writable) {
    public Role {
        if (id.isBlank() || instructions.isBlank()) throw new IllegalArgumentException("Empty role");
        readable = Set.copyOf(readable);
        writable = Set.copyOf(writable);
        if (!readable.containsAll(writable)) throw new IllegalArgumentException("Writes require read access");
    }
}
