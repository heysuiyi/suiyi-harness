package online.putl.harness;

import online.putl.harness.agent.Skill;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Definitions are shared. Eligibility is fixed at open and activation lasts for one serial run. */
final class SessionSkills {
    private final Map<String, Skill> available = new LinkedHashMap<>();
    private final Set<String> active = new HashSet<>();

    void installLoader(WorkspaceContext context) {
        var spec = new Tool.Spec("load_skill", "Activate a listed skill for the rest of this task",
                Map.of("name", "Skill name from the catalog"));
        context.tool(Tool.responding(spec, i -> available.containsKey(i.call().arguments().get("name")),
                (i, progress) -> {
                    active.add(i.call().arguments().get("name"));
                    return Tool.Result.next(new Observation.Output("Skill activated"));
                }));
        // Resolution must wait for later initializers to register any scope-dependent tools.
        context.contribute(view -> {
            if (available.isEmpty()) view.disable(spec.name());
        });
        context.data((snapshot, role, task) -> available.values().stream()
                .map(skill -> ContextAssembler.Block.data("agent/catalog/" + skill.name(),
                        skill.name() + ": " + skill.description(), 0, true))
                .toList());
    }

    void resolve(List<Skill> skills, Set<String> tools) {
        for (var skill : skills) {
            if (tools.containsAll(skill.requiredTools())) available.put(skill.name(), skill);
        }
    }

    boolean activate(List<String> names) {
        if (!available.keySet().containsAll(names)) return false;
        active.addAll(names);
        return true;
    }

    void contribute(WorkspaceView view) {
        for (var skill : available.values()) {
            if (active.contains(skill.name())) {
                view.instruction("agent/skill/" + skill.name(), skill.instructions());
            }
        }
    }

    void clear() { active.clear(); }
}
