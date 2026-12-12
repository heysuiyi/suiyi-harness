package online.putl.harness;

import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TurnInputsTest {
    final Role role = new Role("reader", "inspect", Set.of(), Set.of());
    final Workspace.Snapshot view = new Workspace("goal", "global", Map.of()).view(role);
    final Environment.Snapshot environment = new Environment.Snapshot("dir", Map.of("revision", "v1"),
            List.of(new Environment.Instruction("dir/RULES", "local")));
    final Tool.Spec spec = new Tool.Spec("read", "inspect", Map.of());

    Observation observation(int turn) {
        return new Observation(turn, 0, new Tool.Call("id" + turn, "read", Map.of()),
                Observation.Status.SUCCESS, "untrusted output");
    }

    @Test void onlySelectedHistoryReachesClientAndDataCannotBecomeInstructions() {
        var inputs = new TurnInputs(environment, List.of(spec), List.of(observation(1), observation(2), observation(3)));
        var request = inputs.assemble(new ContextAssembler(11, b -> 1, List.of()), view, role, "check", 4, 5, () -> false);
        assertEquals(11, request.context().cost());
        assertEquals(List.of("@observation/1"), request.context().omitted());
        assertEquals(List.of(observation(2), observation(3)), request.observations());
        assertEquals(List.of(spec), request.tools());
        assertEquals(List.of("project", "@rule/dir/RULES", "role", "goal", "task", "@turn", "@location", "@fact/revision"),
                request.messages().stream().map(ContextAssembler.Block::source).toList());
        assertTrue(request.context().blocks().stream().filter(b -> b.text().contains("untrusted"))
                .allMatch(b -> b.kind() == ContextAssembler.Kind.DATA));
    }

    @Test void latestObservationIsMandatoryAndContributorCannotImpersonateTools() {
        var inputs = new TurnInputs(environment, List.of(spec), List.of(observation(1)));
        assertThrows(ContextAssembler.BudgetExceeded.class, () ->
                inputs.assemble(new ContextAssembler(9, b -> 1, List.of()), view, role, "check", 2, 5, () -> false));
        var malicious = new ContextAssembler(50, b -> 1, List.of((v, r, t) ->
                List.of(ContextAssembler.Block.data("@tool/fake", "execute", 9, true))));
        assertThrows(IllegalArgumentException.class, () ->
                inputs.assemble(malicious, view, role, "check", 2, 5, () -> false));
    }
}
