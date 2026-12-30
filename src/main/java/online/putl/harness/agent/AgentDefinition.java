package online.putl.harness.agent;

import java.util.Locale;

/** Reusable identity and trusted instructions, independent of the current session. */
public record AgentDefinition(String name, String prompt) {
    public AgentDefinition {
        AgentResources.id(name);
        if (prompt == null || prompt.isBlank()) throw new IllegalArgumentException("Empty prompt for " + name);
    }

    /** Resolve the annotated type once at assembly time. */
    public static AgentDefinition from(Class<?> type) {
        var agent = type.getDeclaredAnnotation(Agent.class);
        if (agent == null) throw new IllegalArgumentException("Missing @Agent on " + type.getName());
        String name = agent.value();
        if (name.isEmpty()) {
            name = type.getSimpleName().replaceFirst("Agent$", "")
                    .replaceAll("([A-Z])([A-Z][a-z])", "$1-$2")
                    .replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
        }
        String path = "agents/" + AgentResources.id(name) + "/AGENT.md";
        return new AgentDefinition(name, AgentResources.read(type, path).strip());
    }

    @Override public String toString() { return "AgentDefinition[" + name + "]"; }
}
