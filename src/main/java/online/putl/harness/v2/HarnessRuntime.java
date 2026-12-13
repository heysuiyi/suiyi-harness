package online.putl.harness.v2;

import online.putl.harness.Role;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.identity.AgentProfile;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

/** Host-defined execution order. Each stage gets its own model history and tool grants. */
@FunctionalInterface
public interface HarnessRuntime {
    record Stage(AgentProfile actor, String task, BiPredicate<ModelRequest, Decision.Finish> acceptance) {
        public Stage {
            Objects.requireNonNull(actor);
            Objects.requireNonNull(acceptance);
            if (task.isBlank()) throw new IllegalArgumentException("Empty stage task");
        }

        public Stage(AgentProfile actor, String task) {
            this(actor, task, (request, finish) -> true);
        }
    }

    List<Stage> plan(String task, Set<String> registeredTools);

    static HarnessRuntime single() {
        var role = new Role("assistant", "Respond to the user's request.", Set.of(), Set.of());
        return (task, tools) -> List.of(new Stage(new AgentProfile(role, tools), task));
    }

    static HarnessRuntime sequence(AgentProfile... actors) {
        var order = List.of(actors);
        if (order.isEmpty()) throw new IllegalArgumentException("Missing actors");
        return (task, tools) -> order.stream().map(actor -> new Stage(actor, task)).toList();
    }
}
