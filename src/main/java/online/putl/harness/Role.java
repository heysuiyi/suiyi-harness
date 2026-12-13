package online.putl.harness;

import java.util.Objects;
import java.util.Set;

/** A single identity for tool grants, reading history and artifact permissions. */
public record Role(String id, String instructions, Set<String> allowedTools, Set<String> readable, Set<String> writable) {
    public Role(String id, String instructions, Set<String> allowedTools) {
        this(id, instructions, allowedTools, Set.of(), Set.of());
    }

    public Role {
        if (id.isBlank()) throw new IllegalArgumentException("Empty role");
        Objects.requireNonNull(instructions);
        allowedTools = Set.copyOf(allowedTools);
        readable = Set.copyOf(readable);
        writable = Set.copyOf(writable);
        if (!readable.containsAll(writable)) throw new IllegalArgumentException("Writes require read access");
    }
}
