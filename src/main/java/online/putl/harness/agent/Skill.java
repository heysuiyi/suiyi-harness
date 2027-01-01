package online.putl.harness.agent;

import online.putl.harness.runtime.tool.Tool;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

/** A trusted method of work. Dependencies never register tools or grant permissions. */
public record Skill(String name, String description, String instructions, Set<String> requiredTools) {
    public Skill {
        AgentResources.id(name);
        if (description == null || description.isBlank() || instructions == null || instructions.isBlank()) {
            throw new IllegalArgumentException("Missing description or instructions for skill " + name);
        }
        requiredTools = Set.copyOf(requiredTools);
        requiredTools.forEach(Tool::validateName);
    }

    /** Read only this classpath skill. Its header is a small line format, not general YAML. */
    public static Skill from(Class<?> anchor, String id) {
        var path = "skills/" + AgentResources.id(id) + "/SKILL.md";
        var source = AgentResources.read(anchor, path);
        try {
            return parse(id, source);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid skill resource: " + path, e);
        }
    }

    /** Parse an application-selected UTF-8 skill using the same header rules as classpath loading. */
    public static Skill parse(String id, String source) {
        AgentResources.id(id);
        source = source.replace("\r\n", "\n");
        int end = source.indexOf("\n---\n");
        if (!source.startsWith("---\n") || end < 4) {
            throw new IllegalArgumentException("Missing skill header");
        }
        var fields = new HashMap<String, String>();
        for (var line : source.substring(4, end).split("\n", -1)) {
            int separator = line.indexOf(':');
            if (separator < 1) throw new IllegalArgumentException("Malformed skill header");
            var key = line.substring(0, separator);
            var value = line.substring(separator + 1).strip();
            if (!Set.of("name", "description", "requires-tools").contains(key)
                    || value.isEmpty() || fields.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("Unknown, empty or repeated skill field");
            }
        }
        if (!id.equals(fields.get("name"))) throw new IllegalArgumentException("Mismatched skill name");
        var description = fields.get("description");
        if (description == null || "[{|>".indexOf(description.charAt(0)) >= 0 || description.contains("\r")) {
            throw new IllegalArgumentException("Expected a single line of description");
        }
        return new Skill(id, description, source.substring(end + 5).strip(),
                dependencies(fields.getOrDefault("requires-tools", "[]")));
    }

    private static Set<String> dependencies(String list) {
        if (!list.startsWith("[") || !list.endsWith("]")) {
            throw new IllegalArgumentException("Expected a list of tool names");
        }
        var names = list.substring(1, list.length() - 1);
        if (names.isBlank()) return Set.of();
        var tools = new HashSet<String>();
        for (var name : names.split(",", -1)) {
            if (!tools.add(name.strip())) throw new IllegalArgumentException("Repeated tool dependency");
        }
        return tools;
    }

    @Override public String toString() { return "Skill[" + name + "]"; }
}
