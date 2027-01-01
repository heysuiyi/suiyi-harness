package online.putl.harness;

import online.putl.harness.agent.Skill;
import online.putl.harness.approval.ReviewSpec;
import online.putl.harness.approval.RiskLevel;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;

/** Definitions are shared. Eligibility is fixed at open and activation lasts for one serial run. */
final class SessionSkills {
    static final ReviewSpec<Object> LOADER = ReviewSpec.of(RiskLevel.LOW);
    private final Map<String, Skill> available = new LinkedHashMap<>();
    private final Set<String> active = new HashSet<>();
    private List<ContextAssembler.Block> catalog;

    void installLoader(WorkspaceContext context) {
        var spec = new Tool.Spec("load_skill", "Activate a listed skill for the rest of this task",
                Map.of("name", "Skill name from the catalog"));
        context.tool(Tool.of(spec, i -> available.containsKey(i.call().arguments().get("name")),
                (i, progress) -> {
                    active.add(i.call().arguments().get("name"));
                    return Tool.Result.next(new Observation.Output("Skill activated"));
                }), ExecutionMode.SINGLE, LOADER);
        // Resolution must wait for later initializers to register any scope-dependent tools.
        context.contribute(view -> {
            if (available.isEmpty()) view.disable(spec.name());
        });
        catalog = new ArrayList<>();
        context.data((snapshot, role, task) -> catalog);
    }

    void resolve(List<Skill> skills, Set<String> tools) {
        for (var skill : skills) {
            if (!tools.containsAll(skill.requiredTools())) continue;
            available.put(skill.name(), skill);
            if (catalog != null) catalog.add(ContextAssembler.Block.data("agent/catalog/" + skill.name(),
                    skill.name() + ": " + skill.description(), 0, true));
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

    List<String> active() { return active.stream().sorted().toList(); }
    void clear() { active.clear(); }
}
