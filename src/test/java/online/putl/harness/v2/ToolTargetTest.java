package online.putl.harness.v2;

import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ToolTargetTest {
    private static final Tool.Spec EDIT = new Tool.Spec("edit", "Update the active item", Map.of("text", "New text"));

    private static Decision edit(String id) {
        return new Decision.Use(new Tool.Call(id, "edit", Map.of("text", "draft")));
    }

    @Test void sameToolRemainsEnabledButAnApprovalForANeverAuthorizesB() {
        var selected = new AtomicReference<>("internal/A#1");
        var approvals = new ArrayList<Tool.Invocation>();
        var writes = new ArrayList<String>();
        var terminal = new Communication() {
            @Override public boolean approve(Tool.Invocation action) {
                approvals.add(action);
                if (approvals.size() == 1) selected.set("internal/B#2");
                return true;
            }
        };
        var harness = Harness.builder().workspace(c -> {
            c.communication(terminal);
            c.contribute(view -> view.target("edit", selected.get()));
            c.tool(new Tool(EDIT, c.communication()::approve, invocation -> {
                assertSame(approvals.get(1), invocation);
                writes.add(invocation.target().orElseThrow());
                return "updated";
            }));
        }).model(request -> {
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
        var result = harness.run("update");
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
                c.tool(new Tool(EDIT, i -> fail("Prompt on another target"), i -> fail("Stale edit")));
            }).model(r -> {
                if (r.turn() == 1) {
                    selected.set(scenario.equals("remove") ? null : "B");
                    return edit("a");
                }
                assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
                return new Decision.Finish("skipped");
            }).build();
            assertEquals(RunResult.Status.COMPLETED, harness.run("update").status());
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
            c.tool(new Tool(new Tool.Spec("export", "Export", Map.of()), i -> true, i -> fail()));
            c.tool(new Tool(EDIT, i -> { other.set("v2"); return true; }, i -> {
                assertEquals("document", i.target().orElseThrow());
                attempts.incrementAndGet();
                return "ok";
            }));
        }).model(r -> r.turn() == 1 ? edit("a") : new Decision.Finish("done")).build();
        assertEquals(RunResult.Status.COMPLETED, harness.run("save").status());
        assertEquals(1, attempts.get());
    }

    @Test void conflictingTargetDeclarationsFailBeforeTheModelIsContacted() {
        var harness = Harness.builder().tool(new Tool(EDIT, i -> fail(), i -> fail())).workspace(c -> {
            c.contribute(view -> view.target("edit", "one"));
            c.contribute(view -> view.target("edit", "two"));
        }).model(r -> fail()).build();
        assertEquals(RunResult.Status.RUNTIME_FAILED, harness.run("update").status());
    }

    @Test void misspelledToolNameCannotSilentlyLeaveAnEditUnbound() {
        var harness = Harness.builder().tool(new Tool(EDIT, i -> fail(), i -> fail()))
                .workspace(c -> c.contribute(view -> view.target("edti", "doc")))
                .model(r -> fail()).build();
        assertEquals(RunResult.Status.RUNTIME_FAILED, harness.run("update").status());
    }
}
