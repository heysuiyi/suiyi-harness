package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.client.Decision;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static online.putl.harness.ToolFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class ToolTargetTest {
    private static final Tool.Spec EDIT = new Tool.Spec("edit", "Update the active item", Map.of("text", "New text"));

    private static Decision edit(String id) {
        return useTool(id, "edit", Map.of("text", "draft"));
    }

    @Test void sameToolRemainsEnabledButAnApprovalForANeverAuthorizesB() {
        var selected = new AtomicReference<>("internal/A#1");
        var approvals = new ArrayList<Tool.Invocation>();
        var writes = new ArrayList<String>();
        Approval policy = request -> request.decide(item -> {
            approvals.add(item.material(Tool.Invocation.class).orElseThrow());
            if (approvals.size() == 1) selected.set("internal/B#2");
            return ApprovalDecision.ALLOW;
        });
        var harness = Harness.builder().approvalMode("review", "Review", "Check target", policy)
                .defaultApproval("review").workspace(c -> {
            c.contribute(view -> view.target("edit", selected.get()));
            c.tool(Tool.of(EDIT, i -> true, invocation -> {
                assertSame(approvals.get(1), invocation);
                writes.add(invocation.target().orElseThrow());
                return "updated";
            }), ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.HIGH).callMaterial(i -> i));
        }).decisions(request -> {
            assertFalse(request.toString().contains("internal/"));
            assertEquals(List.of(EDIT), request.tools());
            if (request.turn() == 1) return edit("a");
            assertEquals(Observation.Status.DENIED, request.observations().get(0).status());
            if (request.turn() == 2) {
                assertTrue(writes.isEmpty());
                return edit("b");
            }
            assertEquals(Observation.Status.SUCCESS, request.observations().get(1).status());
            return new Decision.Finish("ok");
        }).build();
        var result = harness.run("update").result();
        assertEquals(RunResult.Status.COMPLETED, result.status());
        assertFalse(result.toString().contains("internal/"));
        assertEquals(List.of("internal/A#1", "internal/B#2"),
                approvals.stream().map(i -> i.target().orElseThrow()).toList());
        assertEquals(List.of("internal/B#2"), writes);
    }

    @Test void targetChangesDuringModelDecisionBlockEvenTheFirstApproval() {
        for (var scenario : List.of("change", "remove", "add")) {
            var selected = new AtomicReference<>(scenario.equals("add") ? null : "A");
            var harness = Harness.builder().workspace(c -> {
                c.contribute(view -> {
                    var key = selected.get();
                    if (key != null) view.target("edit", key);
                });
                c.guard(i -> fail("A stale target must not reach business checks"));
                c.tool(Tool.of(EDIT, i -> fail("Prompt on another target"), i -> fail("Stale edit")));
            }).decisions(r -> {
                if (r.turn() == 1) {
                    selected.set(scenario.equals("remove") ? null : "B");
                    return edit("a");
                }
                assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
                return new Decision.Finish("skipped");
            }).build();
            assertEquals(RunResult.Status.COMPLETED, harness.run("update").result().status());
        }
    }

    @Test void unrelatedToolTargetChangesDoNotInvalidateTheCurrentCall() {
        var other = new AtomicReference<>("v1");
        var attempts = new AtomicInteger();
        var harness = Harness.builder().workspace(c -> {
            c.contribute(view -> {
                view.target("edit", "document");
                view.target("export", other.get());
            });
            c.tool(Tool.of(spec("export", "Export"), i -> true, i -> fail()));
            c.tool(Tool.of(EDIT, i -> { other.set("v2"); return true; }, i -> {
                assertEquals("document", i.target().orElseThrow());
                attempts.incrementAndGet();
                return "ok";
            }));
        }).decisions(thenFinish(edit("a"), "done")).build();
        assertEquals(RunResult.Status.COMPLETED, harness.run("save").result().status());
        assertEquals(1, attempts.get());
    }

    @Test void conflictingTargetDeclarationsFailBeforeTheModelIsContacted() {
        var harness = Harness.builder().tool(Tool.of(EDIT, i -> fail(), i -> fail())).workspace(c -> {
            c.contribute(view -> view.target("edit", "one"));
            c.contribute(view -> view.target("edit", "two"));
        }).decisions(r -> fail()).build();
        assertEquals(RunResult.Status.RUNTIME_FAILED, harness.run("update").result().status());
    }

    @Test void misspelledToolNameCannotSilentlyLeaveAnEditUnbound() {
        var harness = Harness.builder().tool(Tool.of(EDIT, i -> fail(), i -> fail()))
                .workspace(c -> c.contribute(view -> view.target("edti", "doc")))
                .decisions(r -> fail()).build();
        assertEquals(RunResult.Status.RUNTIME_FAILED, harness.run("update").result().status());
    }
}
