package online.putl.harness;

import online.putl.harness.agent.Skill;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Definitions are shared. Eligibility is fixed at open and activation lasts for one serial run. */
final class SessionSkills {
    private final Map<String, Skill> available = new LinkedHashMap<>();
    private final Set<String> active = new HashSet<>();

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
