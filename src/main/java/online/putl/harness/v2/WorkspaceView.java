package online.putl.harness.v2;

import online.putl.harness.AgentRuntime;
import online.putl.harness.Role;
import online.putl.harness.runtime.environment.Environment;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One actor's current environment. Contributors can narrow, never expand, its tool grants. */
public final class WorkspaceView {
    private final Role role;
    private final String task;
    private final Map<String, Environment.Instruction> instructions = new LinkedHashMap<>();
    private final Map<String, String> facts = new LinkedHashMap<>();
    private final Set<String> disabled = new HashSet<>();
    private final Map<String, String> targets = new LinkedHashMap<>();
    private String location = "";

    WorkspaceView(Role role, String task) {
        this.role = role;
        this.task = task;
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

    public void disable(String tool) { disabled.add(tool); }

    /** Pin this tool to the current opaque business target or revision for this decision only. */
    public void target(String tool, String key) {
        if (key.isBlank()) throw new IllegalArgumentException("Empty tool target");
        add(targets, tool, key);
    }

    private static <T> void add(Map<String, T> entries, String source, T value) {
        if (source.isBlank() || value == null) throw new IllegalArgumentException("Invalid source");
        var existing = entries.putIfAbsent(source, value);
        if (existing != null && !existing.equals(value)) throw new IllegalStateException("Conflicting source: " + source);
    }

    AgentRuntime.View snapshot(Set<String> registeredTools) {
        for (String tool : targets.keySet()) {
            if (!registeredTools.contains(tool)) throw new IllegalStateException("Target for unknown tool: " + tool);
        }
        var environment = new Environment.Snapshot(location, facts, List.copyOf(instructions.values()));
        return new AgentRuntime.View(environment, disabled, targets);
    }
}
