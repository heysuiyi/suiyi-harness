package online.putl.harness.identity;

import online.putl.harness.Role;

import java.util.Objects;
import java.util.Set;

/** The host grants explicit tools in addition to the role's workspace permissions. */
public record AgentProfile(Role role, Set<String> allowedTools) {
    public AgentProfile {
        Objects.requireNonNull(role);
        allowedTools = Set.copyOf(allowedTools);
    }
}
