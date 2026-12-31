package online.putl.harness;

import online.putl.harness.agent.*;
import online.putl.harness.approval.*;
import online.putl.harness.client.*;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.approval.ApprovalDecision.*;
import static online.putl.harness.approval.RiskLevel.*;
import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.*;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalModeTest {
    private static final TaskRequest TASK = new TaskRequest("choose full-access");
    private static final Tool<Void> EDIT = Tool.of(spec("edit", "Edit"), i -> true, i -> "changed");
    private static final Tool<Void> READ = Tool.of(spec("read", "Read"), i -> true, i -> "read");
    private static final ModelClient FINISH = r -> new Decision.Finish("ok");

    private static String hint(ModelRequest request) {
        var hints = request.messages().stream().filter(b -> b.source().equals("@approval")).toList();
        assertEquals(1, hints.size());
        assertEquals(hints, request.context().blocks().stream().filter(b -> b.source().equals("@approval")).toList());
        assertTrue(hints.get(0).required());
        assertEquals(ContextAssembler.Kind.INSTRUCTION, hints.get(0).kind());
        return hints.get(0).text();
    }

    @Test void catalogIsOrderedImmutableAndDoesNotPublishImplementations() {
        var plain = Harness.builder().model(FINISH).build();
        assertTrue(plain.approvalModes().isEmpty());
        assertTrue(plain.defaultApprovalId().isEmpty());
        Approval shared = request -> request.decide(i -> ALLOW);
        var builder = Harness.builder().model(FINISH).standardApprovals()
                .approvalMode("a", "Reviewer", "one", shared).approvalMode("A", "Reviewer", "two", shared);
        var harness = builder.build();
        builder.approvalMode("later", "Other", "other", shared);
        assertEquals("manual", harness.defaultApprovalId().orElseThrow());
        assertEquals(List.of("manual", "full-access", "a", "A"),
                harness.approvalModes().stream().map(ApprovalDescriptor::id).toList());
        assertThrows(UnsupportedOperationException.class, () -> harness.approvalModes().clear());
        assertEquals(3, ApprovalDescriptor.class.getRecordComponents().length);
        assertEquals(5, builder.build().approvalModes().size());
    }

    @Test void rejectsInvalidDefaultsRegistrationsAndMissingRiskBeforeFirstRequest() {
        for (var builder : List.of(Harness.builder().standardApprovals().standardApprovals(),
                Harness.builder().standardApprovals().defaultApproval("full-access"),
                Harness.builder().approvalMode("id", "n", "test", Approval.manual()),
                Harness.builder().approvalMode("id", "n", "test", Approval.fullAccess()).defaultApproval("id"),
                Harness.builder().approvalMode("full-access", "n", "test", Approval.manual()).defaultApproval("full-access"),
                Harness.builder().defaultApproval("manual"),
                Harness.builder().standardApprovals().approvalMode("bad id", "n", "test", Approval.manual()),
                Harness.builder().standardApprovals().approvalMode("id", " ", "test", Approval.manual()),
                Harness.builder().standardApprovals().approvalMode("id", "n", "test", null),
                Harness.builder().standardApprovals().tool(EDIT),
                Harness.builder().standardApprovals().workspace(Workspace.builder().tool(READ).build()))) {
            assertThrows(RuntimeException.class, () -> builder.model(r -> fail()).build());
        }
        var closed = new AtomicBoolean();
        var dynamic = Harness.builder().model(r -> fail()).standardApprovals().workspace(ctx -> {
            ctx.own(() -> closed.set(true));
            ctx.resource("late", c -> c.tool(EDIT));
        }).build();
        assertThrows(IllegalStateException.class, dynamic::open);
        assertTrue(closed.get());
    }

    @Test void explicitInvalidSelectionNeverFallsBackEvenWhenNoModesAreInstalled() {
        for (var builder : List.of(Harness.builder(), Harness.builder().standardApprovals())) {
            var h = builder.model(r -> fail()).build();
            try (var s = h.open()) {
                for (var mode : Arrays.asList("", " ", null, "stale", " full-access", "FULL-ACCESS")) {
                    var execution = s.newRun(TASK).approvalMode(mode);
                    var result = execution.run();
                    assertEquals(DENIED, result.status());
                    assertTrue(result.trace().isEmpty());
                    assertTrue(result.metadata(Object.class).isEmpty());
                    assertThrows(IllegalStateException.class, execution::run);
                }
            }
        }
    }

    @Test void onlyThisTaskReceivesTheSelectionAndTheActivatedSkills() {
        var requests = new ArrayList<ModelRequest>();
        var workspace = Workspace.builder().install(Workspace.skillLoader())
                .skill(new Skill("proofread", "Check", "Review carefully", Set.of("read")))
                .tool(READ, PARALLEL, ReviewSpec.of(LOW))
                .resource("edit", c -> c.tool(EDIT, SERIAL, ReviewSpec.of(HIGH))).build();
        var h = Harness.builder().model(r -> { requests.add(r); return FINISH.decide(r); })
                .agent(new AgentDefinition("writer", "Write")).standardApprovals().workspace(workspace).build();
        try (var s = h.open()) {
            var both = s.newRun(TASK).skills("proofread").approvalMode("full-access");
            assertTrue(requests.isEmpty());
            assertEquals(COMPLETED, s.run(TASK).status());
            assertEquals(COMPLETED, both.run().status());
            assertThrows(IllegalStateException.class, both::run);
            assertThrows(IllegalStateException.class, () -> both.skills("other"));
            assertEquals(COMPLETED, s.newRun(TASK).approvalMode("full-access").run().status());
            assertEquals(COMPLETED, s.newRun(TASK).skills("proofread").run().status());
            assertEquals(DENIED, s.newRun(TASK).skills("missing").run().status());
            assertEquals(COMPLETED, s.run(TASK).status());
        }
        assertEquals(5, requests.size());
        for (int i = 0; i < requests.size(); i++) {
            var r = requests.get(i);
            assertEquals(i == 1 || i == 2, hint(r).contains("均无需"));
            assertEquals(i == 1 || i == 3, r.messages().stream().anyMatch(b -> b.text().equals("Review carefully")));
            if (i == 0 || i > 2) {
                assertTrue(hint(r).contains("由用户确认：edit"));
                assertTrue(hint(r).contains("直接执行：load_skill、read"));
            }
            assertEquals(EDIT.spec(), r.tools().get(0));
        }
    }

    @Test void concurrentStartIsRejectedAndCannotClearRunningModeOrReleaseTheSession() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var count = new AtomicInteger();
        var h = Harness.builder().standardApprovals().tool(EDIT, SERIAL, ReviewSpec.of(HIGH)).model(r -> {
            if (count.getAndIncrement() == 0) {
                assertTrue(hint(r).contains("均无需"));
                entered.countDown();
                try { assertTrue(release.await(5, SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            } else assertTrue(hint(r).contains("由用户确认"));
            return FINISH.decide(r);
        }).build();
        try (var s = h.open()) {
            var job = s.newRun(TASK).approvalMode("full-access");
            var future = CompletableFuture.supplyAsync(job::run);
            var busy = s.newRun(TASK);
            try {
                assertTrue(entered.await(5, SECONDS));
                assertThrows(IllegalStateException.class, job::run);
                assertThrows(IllegalStateException.class, busy::run);
                assertThrows(IllegalStateException.class, s::close);
            } finally { release.countDown(); }
            assertEquals(COMPLETED, future.get(5, SECONDS).status());
            assertThrows(IllegalStateException.class, busy::run);
            assertEquals(COMPLETED, s.newRun(TASK).run().status());
            assertThrows(IllegalStateException.class, job::run);
            assertEquals(2, count.get());
        }
    }

    @Test void twoUsersHaveSeparateModesAndNoPreferenceIsInferredFromConversationText() throws Exception {
        var both = new CyclicBarrier(2);
        var writes = new AtomicInteger();
        var receipts = new AtomicInteger();
        var h = Harness.builder().standardApprovals().workspace(c -> {
            var user = c.input(String.class);
            c.communication(new Communication() {
                @Override public Optional<String> deferTools(PendingBatch batch) {
                    assertEquals("manual-user", user);
                    return Optional.of("ticket" + receipts.incrementAndGet());
                }
            });
            c.tool(Tool.of(EDIT.spec(), i -> true, i -> {
                assertEquals("direct-user", user);
                writes.incrementAndGet();
                return "saved";
            }), SERIAL, ReviewSpec.of(HIGH));
        }).model(r -> {
            if (r.turn() == 2) return FINISH.decide(r);
            try { both.await(5, SECONDS); }
            catch (Exception e) { throw new AssertionError(e); }
            return useTool("one", "edit");
        }).build();
        try (var a = h.open("manual-user"); var b = h.open("direct-user")) {
            var direct = CompletableFuture.supplyAsync(() -> b.newRun(TASK).approvalMode("full-access").run());
            assertEquals(NEEDS_INPUT, a.run(TASK).status());
            assertEquals(COMPLETED, direct.get(5, SECONDS).status());
            assertEquals(1, writes.get());
            assertEquals(1, receipts.get());
        }
    }

    @Test void failedCancelledAndThrowingStartsRemainConsumed() {
        var cancel = new AtomicBoolean(true);
        var h = Harness.builder().standardApprovals().workspace(c -> c.communication(new Communication() {
            @Override public boolean cancelled() { return cancel.get(); }
        })).model(r -> { throw new IllegalArgumentException("model"); }).build();
        try (var s = h.open()) {
            var cancelled = s.newRun(TASK);
            assertEquals(CANCELLED, cancelled.run().status());
            cancel.set(false);
            assertThrows(IllegalStateException.class, cancelled::run);
            var failed = s.newRun(TASK);
            assertEquals(MODEL_FAILED, failed.run().status());
            assertThrows(IllegalStateException.class, failed::run);
            var invalid = s.newRun(TASK).skills("unavailable");
            assertThrows(IllegalStateException.class, invalid::run);
            assertThrows(IllegalStateException.class, invalid::run);
        }
    }

    @Test void visibleHintsAreBudgetedOnceBeforeTheRoleAndRecomputedForEachStage() {
        var seen = new ArrayList<ModelRequest>();
        var hidden = Tool.of(spec("hidden", "hidden"), i -> fail(), i -> fail());
        var plan = HarnessRuntime.sequence(new Role("read", "reader", Set.of("hidden", "read")),
                new Role("write", "writer", Set.of("edit")));
        var workspace = Workspace.builder().tool(hidden, SINGLE, ReviewSpec.of(HIGH))
                .tool(EDIT, SERIAL, ReviewSpec.of(NORMAL)).tool(READ, SERIAL, ReviewSpec.of(LOW))
                .resource("filter", c -> c.contribute(v -> { v.disable("hidden"); v.instruction("first", "rule"); }))
                .build();
        var estimated = new AtomicReference<ModelRequest>();
        var h = Harness.builder().standardApprovals().workspace(workspace).runtime(plan)
                .requestBudget(9999, 0, r -> { estimated.set(r); return 1; })
                .model((StreamingModelClient) (r, stream) -> {
                    assertSame(estimated.get(), r);
                    assertEquals(List.of("@rule/first", "@approval", "role", "task"),
                            r.messages().stream().limit(4).map(ContextAssembler.Block::source).toList());
                    assertFalse(hint(r).contains("hidden"));
                    seen.add(r);
                    return FINISH.decide(r);
                }).build();
        try (var s = h.open()) {
            assertEquals(COMPLETED, s.newRun(TASK).approvalMode("full-access").run().status());
            assertEquals(COMPLETED, s.run(TASK).status());
        }
        assertEquals(List.of(true, true, true, false), seen.stream().map(r -> hint(r).contains("均无需")).toList());
        assertTrue(hint(seen.get(3)).contains("由用户确认：edit"));
    }

    @Test void hintsAreMandatoryAndUntrustedDisplayTextNeverBecomesInstructions() {
        var estimate = new AtomicInteger();
        var builder = Harness.builder().tool(EDIT, SERIAL, ReviewSpec.of(HIGH)).model(r -> fail())
                .approvalMode("policy", "unsafe", "unsafe", req -> fail()).defaultApproval("policy")
                .requestBudget(10, 1, r -> {
                    estimate.incrementAndGet();
                    assertTrue(hint(r).contains("按参数判断：edit"));
                    assertFalse(r.toString().contains("unsafe"));
                    return 10;
                });
        assertEquals(CONTEXT_LIMIT, builder.build().run("edit").status());
        assertEquals(CONTEXT_LIMIT, builder.contextBudget(32).build().run("edit").status());
        assertEquals(1, estimate.get());
        var broken = new Approval() {
            @Override public ApprovalHint describe(ApprovalTool tool) { throw new SecurityException("private"); }
            @Override public ApprovalResult review(ApprovalRequest request) { return fail(); }
        };
        assertEquals(RUNTIME_FAILED, Harness.builder().model(r -> fail()).tool(EDIT, SINGLE, ReviewSpec.of(HIGH))
                .approvalMode("policy", "p", "p", broken).defaultApproval("policy").build().run("edit").status());
    }

    @Test void builtInLoaderCanActivateARealSkillWithoutApprovingTheEditItDescribes() {
        var h = Harness.builder().standardApprovals().agent(new AgentDefinition("writer", "Write"))
                .workspace(Workspace.builder().install(Workspace.skillLoader())
                        .skill(new Skill("proofread", "Check", "Check the text", Set.of("edit")))
                        .tool(EDIT, SERIAL, ReviewSpec.of(HIGH)).build()).model(r -> {
                    assertTrue(hint(r).contains("由用户确认：edit"));
                    if (r.turn() == 1) return useTool("skill", "load_skill", Map.of("name", "proofread"));
                    assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("Check the text")));
                    return useTool("save", "edit");
                }).build();
        var result = h.run("edit");
        assertEquals(DENIED, result.status());
        assertEquals(List.of("load_skill"), result.observations().stream().map(o -> o.call().name()).toList());
    }
}
