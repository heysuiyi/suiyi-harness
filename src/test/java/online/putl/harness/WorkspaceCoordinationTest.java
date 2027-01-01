package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.client.Decision;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.*;

import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceCoordinationTest {
    @Test void unknownSwitchStopsTheDecisionBeforeTheModelOrTheHandlerRuns() {
        var harness = Harness.builder().tool(Tool.of(EDIT, i -> true, i -> fail("Unexpected write")))
                .workspace(c -> c.contribute(view -> view.disable("edti"))).decisions(r -> fail()).build();
        assertEquals(RUNTIME_FAILED, harness.run("edit").result().status());
    }

    @Test void manualApprovalWithoutAHandoffChannelDeniesTheWrite() {
        var harness = Harness.builder().standardApprovals().workspace(c ->
                c.tool(Tool.of(EDIT, i -> true, i -> fail("Unexpected write")),
                        ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.HIGH)))
                .decisions(r -> r.turn() == 1 ? USE_EDIT : new Decision.Finish(r.observations().get(0).status().name()))
                .build();
        assertEquals(DENIED, harness.run("edit").result().status());
    }

    private static final String SOURCE = "order/OrderService.java";
    private static final Tool.Spec READ = spec("read", "Read source");
    private static final Tool.Spec EDIT = new Tool.Spec("edit", "Update source", Map.of("revision", "Read version"));
    private static final Decision.Use USE_READ = useTool("1", "read");
    private static final Decision.Use USE_EDIT = useTool("2", "edit", Map.of("revision", "v1"));
    private static final TextEvidence SPAN = new TextEvidence(SOURCE, "v1", "text", 0, 4, 0);

    private static Tool<Void> reader() {
        Tool.Reader read = i -> new Observation.Output("code", List.of(SPAN));
        return Tool.of(READ, i -> true, read);
    }

    private static boolean sees(TurnRequest request, String source, String text) {
        return request.messages().stream().anyMatch(b -> b.source().equals(source) && b.text().equals(text));
    }

    @Test void readRecordsBeforeNotifyingAndOnlyTheNextDecisionSeesScopedRulesAndSkills() {
        var contexts = new ArrayList<WorkspaceContext>();
        var notices = new AtomicInteger();
        var role = new AtomicReference<Role>();
        Workspace workspace = c -> {
            contexts.add(c);
            var rules = new AtomicBoolean();
            var skills = new AtomicBoolean();
            c.tool(reader());
            c.on(TextEvidence.class, (actor, span) -> {
                role.set(actor);
                assertEquals(span, c.reads(actor).latest().orElseThrow());
                assertTrue(c.reads(actor).covers(SOURCE, "v1", "text", 1, 4));
                assertFalse(c.reads(actor).covers(SOURCE, "v1", "text", 0, 5));
                assertFalse(c.reads(actor).covers(SOURCE, "v1", "summary", 0, 4));
                notices.incrementAndGet();
                rules.set(span.resource().startsWith("order/"));
            });
            c.on(TextEvidence.class, (actor, span) -> skills.set(span.resource().startsWith("order/")));
            c.contribute(view -> {
                view.instruction("AGENTS.md", "project rules");
                if (rules.get()) view.instruction("order/AGENTS.md", "local rules");
            });
            c.data((view, actor, task) -> skills.get()
                    ? List.of(ContextAssembler.Block.data("skill/round", "rounding summary", 1, false)) : List.of());
        };
        var harness = Harness.builder().workspace(workspace).decisions(r -> {
            assertTrue(sees(r, "@rule/AGENTS.md", "project rules"));
            boolean local = r.turn() > 1 || sees(r, "task", "repeat");
            assertEquals(local, sees(r, "@rule/order/AGENTS.md", "local rules"));
            assertEquals(local, sees(r, "skill/round", "rounding summary"));
            assertTrue(r.messages().stream().filter(b -> b.source().startsWith("skill/"))
                    .allMatch(b -> b.kind() == ContextAssembler.Kind.DATA));
            if (r.turn() == 1) {
                assertTrue(r.observations().isEmpty());
                return USE_READ;
            }
            return new Decision.Finish("done");
        }).build();
        try (var a = harness.conversation(); var b = harness.conversation()) {
            assertEquals(COMPLETED, a.prompt("first").result().status());
            assertEquals(COMPLETED, a.prompt("repeat").result().status());
            var history = contexts.get(0).reads(role.get());
            a.close();
            assertTrue(history.latest().isEmpty());
            assertFalse(history.covers(SOURCE, "v1", "text", 0, 4));
            assertThrows(IllegalStateException.class, () -> contexts.get(0).publish(role.get(), SPAN));
            assertEquals(COMPLETED, b.prompt("independent").result().status());
            assertEquals(3, notices.get());
        }
    }

    @Test void deniedFailedAndInvalidReadsNeverSupplyEvidenceOrNotifications() {
        Tool.Reader invalid = i -> new Observation.Output("x", List.of(SPAN));
        for (var tool : List.of(Tool.of(READ, i -> false, i -> fail()), Tool.of(READ, i -> true, invalid),
                Tool.of(READ, i -> true, i -> { throw new IllegalArgumentException(); }))) {
            var harness = Harness.builder().workspace(c -> {
                c.tool(tool);
                c.on(TextEvidence.class, (actor, event) -> fail());
                c.contribute(view -> {
                    assertTrue(c.reads(view.role()).latest().isEmpty());
                    assertFalse(c.reads(view.role()).covers(SOURCE, "v1", "text", 0, 4));
                });
            }).decisions(r -> {
                if (r.turn() == 1) return USE_READ;
                assertNotEquals(Observation.Status.SUCCESS, r.observations().get(0).status());
                return new Decision.Finish("not read");
            }).build();
            assertEquals(COMPLETED, harness.run("read").result().status());
        }
    }

    @Test void approvalCannotOutliveAWritablePhaseAndReopeningKeepsTheHostPhase() {
        var review = new AtomicBoolean();
        var approvals = new AtomicInteger();
        Approval policy = request -> request.decide(item -> {
            assertEquals(USE_EDIT.call(), item.material(Tool.Call.class).orElseThrow());
            approvals.incrementAndGet();
            review.set(true);
            return ApprovalDecision.ALLOW;
        });
        var harness = Harness.builder().approvalMode("review", "Review", "Check phase", policy)
                .defaultApproval("review").workspace(c -> {
            c.tool(Tool.of(EDIT, i -> true, i -> fail("Write after revocation")), ExecutionMode.SERIAL,
                    ReviewSpec.of(RiskLevel.HIGH).callMaterial(Tool.Invocation::call));
            c.contribute(view -> {
                boolean locked = review.get();
                view.instruction("phase", locked ? "review" : "draft");
                if (locked) view.disable("edit");
            });
        }).decisions(r -> {
            if (sees(r, "@rule/phase", "draft")) {
                assertEquals(List.of(EDIT), r.tools());
                return USE_EDIT;
            }
            assertTrue(sees(r, "@rule/phase", "review"));
            assertTrue(r.tools().isEmpty());
            if (r.turn() > 1) assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
            return new Decision.Finish("review");
        }).build();
        assertEquals("review", harness.run("edit").result().message());
        assertEquals("review", harness.run("reopen").result().message());
        assertEquals(1, approvals.get());
    }

    @Test void targetVersionIsCheckedAgainstReadHistoryBeforeAndAfterOneApproval() {
        for (boolean changed : List.of(false, true)) {
            var revision = new AtomicReference<>("v1");
            var writes = new AtomicInteger();
            var approvals = new AtomicInteger();
            var harness = Harness.builder().tool(reader()).workspace(c -> {
                c.guard(i -> i.call().name().equals("read")
                        || (i.call().arguments().get("revision").equals(revision.get())
                        && c.reads(i.role()).covers(SOURCE, revision.get(), "text", 0, 4)));
                c.tool(Tool.of(EDIT, i -> {
                    approvals.incrementAndGet();
                    if (changed) revision.set("v2");
                    return true;
                }, i -> {
                    assertTrue(revision.compareAndSet("v1", "v3"));
                    writes.incrementAndGet();
                    return "edited";
                }));
            }).decisions(r -> switch (r.turn()) {
                case 1 -> USE_READ;
                case 2 -> USE_EDIT;
                default -> new Decision.Finish("done");
            }).build();
            var result = harness.run("edit").result();
            assertEquals(COMPLETED, result.status());
            assertEquals(1, approvals.get());
            assertEquals(changed ? 0 : 1, writes.get());
            assertEquals(changed ? "v2" : "v3", revision.get());
            assertEquals(changed ? Observation.Status.DENIED : Observation.Status.SUCCESS, result.observations().get(1).status());
        }
    }

    @Test void revokedOutputNeverReachesAnotherModelRequest() {
        var permitted = new AtomicBoolean(true);
        var harness = Harness.builder().tool(reader()).workspace(c -> {
            c.on(TextEvidence.class, (role, span) -> permitted.set(false));
            c.authorizingRequests(r -> permitted.get() || r.observations().isEmpty());
        }).decisions(r -> {
            assertEquals(1, r.turn());
            return USE_READ;
        }).build();
        var result = harness.run("read").result();
        assertEquals(DENIED, result.status());
        assertEquals(1, result.trace().size());
        assertEquals("code", result.observations().get(0).text());
    }

    @Test void failedDiscoveryPreservesTheReadAndStopsUseOfPartiallyUpdatedRules() {
        var calls = new AtomicInteger();
        var harness = Harness.builder().tool(reader()).workspace(c ->
                c.on(TextEvidence.class, (role, span) -> { throw new IllegalStateException("private path"); }))
                .decisions(r -> { calls.incrementAndGet(); return USE_READ; }).build();
        try (var session = harness.conversation()) {
            var result = session.prompt("inspect").result();
            assertEquals(RUNTIME_FAILED, result.status());
            assertEquals(Observation.Status.SUCCESS, result.observations().get(0).status());
            assertFalse(result.message().contains("private path"));
            assertEquals(RUNTIME_FAILED, session.prompt("retry").result().status());
            assertEquals(1, calls.get());
        }
    }

    @Test void newRevisionInvalidatesEarlierSpansWithoutMergingSeparatePages() {
        var reads = new ReadHistory();
        reads.record(SPAN);
        reads.record(new TextEvidence(SOURCE, "v2", "text", 0, 2, 0));
        reads.record(new TextEvidence(SOURCE, "v2", "text", 2, 4, 0));
        assertFalse(reads.covers(SOURCE, "v1", "text", 0, 4));
        assertFalse(reads.covers(SOURCE, "v2", "text", 0, 4));
        assertTrue(reads.covers(SOURCE, "v2", "text", 2, 4));
        reads.record(new TextEvidence(SOURCE, "v2", "text", 1, 6, 0));
        reads.record(new TextEvidence(SOURCE, "v2", "text", 2, 3, 0));
        assertTrue(reads.covers(SOURCE, "v2", "text", 2, 6));
        assertFalse(reads.covers(SOURCE, "v2", "text", 0, 6));
    }
}
