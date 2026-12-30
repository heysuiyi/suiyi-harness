package online.putl.harness;

import online.putl.harness.agent.Skill;
import online.putl.harness.module.WorkspaceModule;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceSkillTest {
    private static final Skill CHECK = Skill.from(WorkspaceSkillTest.class, "fact-check");
    private static final Skill POLISH = new Skill("polish", "Polish", "Keep facts intact", Set.of());

    @Test void aModuleReusesDefinitionsAcrossBuildersAndEachBuildTakesASnapshot() {
        var search = new Tool(new Tool.Spec("search", "Search", Map.of()), i -> true, i -> "result");
        WorkspaceModule check = w -> w.skill(CHECK).tool(search);
        var builder = Workspace.builder().install(check);
        var first = builder.build();
        var second = builder.skill(POLISH).build();
        var third = Workspace.builder().skill(POLISH).install(check).build();

        assertEquals(List.of(CHECK), first.skills());
        assertEquals(List.of(CHECK, POLISH), second.skills());
        assertEquals(List.of(POLISH, CHECK), third.skills());
        assertSame(CHECK, third.skills().get(1));
        assertSame(search, first.tools().get(0));
        assertSame(search, third.tools().get(0));
        assertThrows(UnsupportedOperationException.class, () -> first.skills().clear());
    }

    @Test void repeatedOrDiamondInstallationRejectsDuplicateNamesWithoutOverwriting() {
        WorkspaceModule common = w -> w.skill(CHECK);
        WorkspaceModule left = w -> w.install(common);
        WorkspaceModule right = w -> w.install(common);
        assertThrows(IllegalStateException.class, () -> Workspace.builder().install(common).install(common));
        assertThrows(IllegalStateException.class, () -> Workspace.builder().install(left).install(right));
        var other = new Skill(CHECK.name(), "Another", "Unrelated", Set.of());
        assertThrows(IllegalStateException.class, () -> Workspace.builder().install(left).skill(other));
    }

    @Test void dependenciesDoNotInstallToolsAndOldLambdasHaveNoSkills() {
        Workspace old = ctx -> {};
        assertTrue(old.skills().isEmpty());
        assertTrue(Workspace.builder().skill(CHECK).build().tools().isEmpty());
    }
}
