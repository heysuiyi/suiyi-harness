package online.putl.harness.runtime.environment;

import online.putl.harness.Role;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Host-supplied view of the environment for one decision. */
@FunctionalInterface
public interface Environment {
    Snapshot inspect();

    /** Runtime-bound identity for environments with role-specific inputs. */
    default Snapshot inspect(Role role) {
        return inspect();
    }

    /** Only trusted host rules belong here. Keep resource contents in facts or tool results. */
    record Instruction(String source, String text) {
        public Instruction {
            if (source.isBlank() || text.isBlank()) throw new IllegalArgumentException("Empty instruction");
        }
    }

    record Snapshot(String location, Map<String, String> facts, List<Instruction> instructions) {
        public Snapshot {
            Objects.requireNonNull(location, "location");
            facts = Map.copyOf(facts);
            instructions = List.copyOf(instructions);
        }
    }

    static Environment empty() {
        var empty = new Snapshot("", Map.of(), List.of());
        return () -> empty;
    }
}
