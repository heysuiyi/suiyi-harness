package online.putl.harness;

import online.putl.harness.runtime.environment.Environment;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** One actor's current environment. Contributors can narrow, never expand, its tool grants. */
public final class WorkspaceView {
    private final Role role;
    private final String task;
    private final Set<String> registeredTools;
    private final Map<String, Environment.Instruction> instructions = new LinkedHashMap<>();
    private final Map<String, String> facts = new LinkedHashMap<>();
    private final Set<String> disabled = new HashSet<>();
    private final Map<String, String> targets = new LinkedHashMap<>();
    private String location = "";

    WorkspaceView(Role role, String task, Set<String> registeredTools) {
        this.role = role;
        this.task = task;
        this.registeredTools = registeredTools;
    }

    public Role role() { return role; }
    public String task() { return task; }

    public void location(String address) { location = address; }

    public void fact(String name, String value) {
        add(facts, name, value);
    }

    /** Only host-trusted sources may contribute instructions. */
    public void instruction(String source, String text) {
        add(instructions, source, new Environment.Instruction(source, text));
    }

    public void disable(String tool) { disabled.add(registered(tool)); }

    /** Pin this tool to the current opaque business target or revision for this decision only. */
    public void target(String tool, String key) {
        if (key.isBlank()) throw new IllegalArgumentException("Empty tool target");
        add(targets, registered(tool), key);
    }

    private String registered(String name) {
        if (!registeredTools.contains(name)) throw new IllegalStateException("Unknown tool: " + name);
        return name;
    }

    private static <T> void add(Map<String, T> entries, String source, T value) {
        if (source.isBlank() || value == null) throw new IllegalArgumentException("Invalid source");
        var existing = entries.putIfAbsent(source, value);
        if (existing != null && !existing.equals(value)) throw new IllegalStateException("Conflicting source: " + source);
    }

    Environment.Snapshot environment() {
        return new Environment.Snapshot(location, facts, List.copyOf(instructions.values()));
    }

    Map<String, String> targets() { return Map.copyOf(targets); }
    Set<String> disabled() { return Set.copyOf(disabled); }

    boolean permits(String tool, String target) {
        return !disabled.contains(tool) && Objects.equals(targets.get(tool), target);
    }
}
