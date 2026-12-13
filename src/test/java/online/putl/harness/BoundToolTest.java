package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BoundToolTest {
    private record Evidence(String source, int version) {}
    private record Edit(String replacement, List<Evidence> evidence) {}
    private static final Tool.Spec EDIT = new Tool.Spec("edit", "Preview a change", Map.of("mode", "Edit mode"));
    private static final Map<String, String> PUBLIC = Map.of("mode", "preview");

    private static Decision.Use edit(String id) {
        return new Decision.Use(new Tool.Call(id, EDIT.name(), PUBLIC));
    }

    @Test void onlyPublicArgumentsAndTheSelectedSummaryReachTheNextRequest() {
        var plan = new Edit("private-md".repeat(6_400), List.of(new Evidence("private-source", 3)));
        var decision = edit("1").withInput(plan);
        assertFalse(decision.toString().contains("private-"));
        var tool = Tool.bound(EDIT, Edit.class, e -> e.replacement() != null, (i, e) -> {
            assertEquals(plan, e);
            return true;
        }, (i, e, progress) -> {
            assertEquals(plan, e);
            return Tool.Result.next(new Observation.Output("preview ready"));
        });
        var result = Harness.builder().tool(tool).contextBudget(512).maxTurns(2).model(r -> {
            if (r.turn() == 1) return decision;
            assertFalse(r.context().blocks().toString().contains("private-"));
            assertFalse(r.observations().toString().contains("private-"));
            var visible = r.observations().get(0);
            assertEquals(PUBLIC, visible.call().arguments());
            assertEquals("preview ready", visible.text());
            return new Decision.Finish("ok");
        }).build().run("edit");
        assertEquals(RunResult.Status.COMPLETED, result.status());
        assertFalse(result.toString().contains("private-"));
    }

    @Test void validatesBothArgumentSetsBeforeAuthorizationAndAllowsExplicitDeletion() {
        var deletion = new Edit("", null);
        var calls = List.<Decision>of(
                edit("1"), edit("2").withInput("private-wrong-type"),
                edit("3").withInput(new Edit(null, null)),
                new Decision.Use(new Tool.Call("4", EDIT.name(), Map.of())).withInput(deletion),
                new Decision.Use(new Tool.Call("5", "read", Map.of())).withInput(deletion),
                edit("6").withInput(deletion));
        var bound = Tool.bound(EDIT, Edit.class, e -> e.replacement() != null, (i, e) -> {
            assertEquals("6", i.call().id());
            return true;
        }, (i, e, progress) -> {
            assertEquals(deletion, e);
            return Tool.Result.pause("ref");
        });
        var plain = new Tool(new Tool.Spec("read", "Read", Map.of()), i -> fail(), i -> fail());
        var result = Harness.builder().tool(bound).tool(plain).maxTurns(calls.size())
                .model(r -> calls.get(r.turn() - 1)).build().run("edit");
        assertEquals(RunResult.Status.NEEDS_INPUT, result.status());
        assertEquals(6, result.observations().size());
        result.observations().subList(0, 5).forEach(o -> assertEquals(Observation.Status.INVALID_ARGUMENTS, o.status()));
        assertFalse(result.toString().contains("private-"));
    }

    @Test void approvalCannotTransferThePrivateInputToANewTarget() {
        var target = new AtomicReference<>("A");
        var tool = Tool.bound(EDIT, Edit.class, e -> true, (i, e) -> {
            assertEquals("A", i.target().orElseThrow());
            target.set("B");
            return true;
        }, (i, e, progress) -> fail("Stale edit"));
        var result = Harness.builder().tool(tool).workspace(c -> c.contribute(v -> v.target(EDIT.name(), target.get())))
                .model(r -> r.turn() == 1 ? edit("1").withInput(new Edit("private-text", null))
                        : new Decision.Finish("skipped")).build().run("edit");
        assertEquals("B", target.get());
        assertEquals(Observation.Status.DENIED, result.observations().get(0).status());
        assertFalse(result.toString().contains("private-"));
    }

    @Test void comparesFullPrivateInputsEvenWhenTheirHashesAndPublicSummariesMatch() {
        var first = "private-".repeat(100) + "Aa";
        var second = "private-".repeat(100) + "BB";
        assertEquals(first.hashCode(), second.hashCode());
        var inputs = List.of(first, first, second, second, second);
        var tool = Tool.bound(EDIT, Edit.class, e -> true, (i, e) -> true,
                (i, e, progress) -> Tool.Result.next(new Observation.Output("same")));
        var harness = Harness.builder().tool(tool).maxTurns(5)
                .stopOnRepetition(2, Set.of(EDIT.name()))
                .model(r -> edit("call-" + r.turn()).withInput(new Edit(inputs.get(r.turn() - 1), null)))
                .build();
        for (int run = 0; run < 2; run++) {
            var result = harness.run("preview");
            assertEquals(RunResult.Status.NO_PROGRESS, result.status());
            assertEquals(4, result.observations().size());
            assertFalse(result.toString().contains("private-"));
        }
    }
}
