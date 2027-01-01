package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;

import java.util.*;
import java.util.function.BiPredicate;

/** Declarative stage selection. The runtime owns all loops, allowances and handoffs. */
@FunctionalInterface
public interface AgentPlan {
    List<Stage> stages(String task, Set<String> registeredTools);

    record Stage(Role role, String task, BiPredicate<TurnRequest, Decision.Finish> acceptance) {
        public Stage {
            Objects.requireNonNull(role);
            Objects.requireNonNull(acceptance);
            if (task.isBlank()) throw new IllegalArgumentException("Empty stage task");
        }

        public Stage(Role role, String task) {
            this(role, task, (request, finish) -> true);
        }
    }

    static AgentPlan single() { return single("assistant", "", (request, finish) -> true); }

    static AgentPlan single(String name, String prompt, BiPredicate<TurnRequest, Decision.Finish> acceptance) {
        return (task, tools) -> List.of(new Stage(new Role(name, prompt, tools), task, acceptance));
    }

    static AgentPlan sequence(Role... roles) {
        var order = List.of(roles);
        if (order.isEmpty()) throw new IllegalArgumentException("Missing roles");
        return (task, tools) -> order.stream().map(role -> new Stage(role, task)).toList();
    }
}
