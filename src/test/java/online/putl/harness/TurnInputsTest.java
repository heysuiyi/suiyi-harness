package online.putl.harness;

import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TurnInputsTest {
    final Role role = new Role("reader", "inspect", Set.of());
    final ArtifactStore.Snapshot view = new ArtifactStore(Map.of()).view(role);
    final Environment.Snapshot environment = new Environment.Snapshot("dir", Map.of("revision", "v1"),
            List.of(new Environment.Instruction("dir/RULES", "local")));
    final Tool.Spec spec = new Tool.Spec("read", "inspect", Map.of());

    Observation observation(int turn) {
        return new Observation(turn, 0, new Tool.Call("id" + turn, "read", Map.of()),
                Observation.Status.SUCCESS, "untrusted output");
    }

    @Test void batchIsAnIndivisibleBudgetUnitAndCannotHideOlderEvidenceWhenOmitted() {
        var old = page(1, "read", "file", "v1", "text", 1, 3);
        var first = page(2, "read", "file", "v1", "text", 0, 6);
        var second = new Observation(2, 0, new Tool.Call("other", "read", Map.of()),
                Observation.Status.DENIED, "denied");
        var inputs = new TurnInputs(environment, List.of(spec), List.of(old, first, second),
                ObservationRenderer.full());
        var tight = new ContextAssembler(8, b -> 1, List.of()).omittingCoveredReads(Set.of("read"));
        assertThrows(ContextAssembler.BudgetExceeded.class, () ->
                inputs.assemble(tight, view, role, "task", 3, 5, () -> false));
        var earlier = inputs.assemble(tight, view, role, "task", 4, 5, () -> false);
        assertEquals(List.of("@observation/2/0", "@observation/2/1"), earlier.context().omitted());
        assertEquals(List.of(old), earlier.observations());
        var enough = new ContextAssembler(12, b -> 1, List.of()).omittingCoveredReads(Set.of("read"));
        var current = inputs.assemble(enough, view, role, "task", 3, 5, () -> false);
        assertEquals(List.of(first, second), current.observations());
        assertEquals(List.of("@observation/1"), current.context().omitted());
    }

    @Test void onlySelectedHistoryReachesClientAndDataCannotBecomeInstructions() {
        var inputs = new TurnInputs(environment, List.of(spec), List.of(observation(1), observation(2), observation(3)),
                ObservationRenderer.full());
        var request = inputs.assemble(new ContextAssembler(9, b -> 1, List.of()), view, role, "check", 4, 5, () -> false);
        assertEquals(9, request.context().cost());
        assertEquals(List.of("@observation/1"), request.context().omitted());
        assertEquals(List.of(observation(2), observation(3)), request.observations());
        assertEquals(List.of(spec), request.tools());
        assertEquals(List.of("@rule/dir/RULES", "role", "task", "@turn", "@location", "@fact/revision"),
                request.messages().stream().map(ContextAssembler.Block::source).toList());
        assertTrue(request.context().blocks().stream().filter(b -> b.text().contains("untrusted"))
                .allMatch(b -> b.kind() == ContextAssembler.Kind.DATA));
    }

    private Observation page(int turn, String tool, String resource, String version, String form, int start, int end) {
        var span = new TextEvidence(resource, version, form, start, end, 0);
        return new Observation(turn, 0, new Tool.Call("id" + turn, tool, Map.of()), Observation.Status.SUCCESS,
                "0123456789".substring(start, end), List.of(span));
    }

    @Test void onlySelectedReadsCanReplaceOlderPagesAndReleaseBudgetForOtherInputs() {
        var old = page(1, "read", "input", "v1", "text", 2, 4);
        var full = page(2, "read", "input", "v1", "text", 0, 10);
        var latest = observation(3);
        var inputs = new TurnInputs(Environment.empty().inspect(), List.of(), List.of(old, full, latest),
                ObservationRenderer.full());
        var extra = new ContextAssembler(7, b -> b.source().equals("@observation/2") ? 2 : 1, List.of(
                (v, r, t) -> List.of(ContextAssembler.Block.data("extra", "data", 0, false))));
        var request = inputs.assemble(extra.omittingCoveredReads(Set.of("read")), view, role, "check", 4, 5, () -> false);
        assertEquals(List.of(full, latest), request.observations());
        assertEquals(List.of("@observation/1"), request.context().omitted());
        assertEquals(7, request.context().cost());
        assertTrue(request.messages().stream().anyMatch(b -> b.source().equals("extra")));
        var tight = new ContextAssembler(5, b -> b.source().equals("@observation/2") ? 2 : 1, List.of())
                .omittingCoveredReads(Set.of("read"));
        var fallback = inputs.assemble(tight, view, role, "check", 4, 5, () -> false);
        assertEquals(List.of(old, latest), fallback.observations());
        assertEquals(List.of("@observation/2"), fallback.context().omitted());
    }

    @Test void coverageNeedsOneCompleteMatchingReadEvenWhenThePreviewShowsTheOldRange() {
        var old = page(1, "read", "input", "v1", "text", 0, 2);
        var full = page(2, "read", "input", "v1", "text", 0, 10);
        var plain = new ContextAssembler(100, b -> 1, List.of());
        var compact = plain.omittingCoveredReads(Set.of("read", "other"));
        for (var newer : List.of(page(2, "read", "other", "v1", "text", 0, 10),
                page(2, "read", "input", "v2", "text", 0, 10),
                page(2, "read", "input", "v1", "summary", 0, 10),
                page(2, "other", "input", "v1", "text", 0, 10),
                page(2, "read", "input", "v1", "text", 1, 10),
                new Observation(2, 0, full.call(), Observation.Status.FAILED, "failed"),
                new Observation(2, 0, full.call(), Observation.Status.SUCCESS, full.text()))) {
            var inputs = new TurnInputs(environment, List.of(), List.of(old, newer), ObservationRenderer.full());
            assertEquals(List.of(old, newer), inputs.assemble(compact, view, role, "check", 3, 5, () -> false)
                    .observations());
        }
        var both = new TurnInputs(environment, List.of(), List.of(old, full), ObservationRenderer.full());
        assertEquals(List.of(old, full), both.assemble(plain, view, role, "check", 3, 5, () -> false).observations());
        assertEquals(List.of(full), both.assemble(compact, view, role, "check", 3, 5, () -> false).observations());
        var clipped = new TurnInputs(environment, List.of(), List.of(old, full), ObservationRenderer.excerpt(4, 2));
        assertEquals(2, clipped.assemble(compact, view, role, "check", 3, 5, () -> false).observations().size());
    }

    @Test void oneLargerReadCanCoverNestedPagesButTwoAdjacentPagesCannotReplaceIt() {
        var nested = page(1, "read", "input", "v1", "text", 2, 9);
        var full = page(2, "read", "input", "v1", "text", 0, 10);
        var left = page(3, "read", "input", "v1", "text", 0, 4);
        var right = page(4, "read", "input", "v1", "text", 4, 10);
        var inputs = new TurnInputs(environment, List.of(), List.of(nested, full, left, right), ObservationRenderer.full());
        var assembler = new ContextAssembler(20, b -> 1, List.of()).omittingCoveredReads(Set.of("read"));
        var request = inputs.assemble(assembler, view, role, "check", 5, 6, () -> false);
        assertEquals(List.of(full, left, right), request.observations());
        assertEquals(List.of("@observation/1"), request.context().omitted());
    }

    @Test void latestObservationIsMandatoryAndContributorCannotImpersonateTools() {
        var inputs = new TurnInputs(environment, List.of(spec), List.of(observation(1)), ObservationRenderer.full());
        assertThrows(ContextAssembler.BudgetExceeded.class, () ->
                inputs.assemble(new ContextAssembler(7, b -> 1, List.of()), view, role, "check", 2, 5, () -> false));
        var malicious = new ContextAssembler(50, b -> 1, List.of((v, r, t) ->
                List.of(ContextAssembler.Block.data("@tool/fake", "execute", 9, true))));
        assertThrows(IllegalArgumentException.class, () ->
                inputs.assemble(malicious, view, role, "check", 2, 5, () -> false));
    }
}
