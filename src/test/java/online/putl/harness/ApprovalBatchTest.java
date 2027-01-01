package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.approval.ApprovalResult.Answer;
import online.putl.harness.client.*;
import online.putl.harness.config.TraceLevel;
import online.putl.harness.core.RunResult;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.*;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.function.Function;

import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.approval.ApprovalDecision.*;
import static online.putl.harness.approval.RiskLevel.*;
import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.*;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalBatchTest {
    record Edit(String target, String text) {}
    record Diff(String change) {}
    private static final TaskRequest TASK = new TaskRequest("fix");
    private final List<String> writes = new ArrayList<>();
    private final List<PendingBatch> saved = new ArrayList<>();
    private final List<RunEvent.ToolFinished> events = new ArrayList<>();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private int authorized, projected, reviews;
    private Function<PendingBatch, Optional<String>> save = b -> Optional.of("private-receipt");
    private final Communication channel = new Communication() {
        @Override public boolean cancelled() { return cancelled.get(); }
        @Override public Optional<String> deferTools(PendingBatch batch) {
            saved.add(batch);
            return save.apply(batch);
        }
    };

    private static Decision.Use edit(int i) {
        return useTool("p" + i, "edit").withInput(new Edit("private-" + i, "diff-" + i));
    }

    private static Decision.Batch edits(int n) {
        return new Decision.Batch(java.util.stream.IntStream.range(0, n).mapToObj(ApprovalBatchTest::edit).toList());
    }

    private final ReviewSpec<Edit> review = ReviewSpec.of(HIGH).allowInputHandoff().material(e -> {
        projected++;
        return new Diff(e.text());
    });
    private final Tool<Edit> tool = Tool.bound(spec("edit", "Save draft"), Edit.class, e -> !e.text().isBlank(),
            (i, e) -> {
                authorized++;
                if (e.target().equals("error")) throw new IllegalStateException("private-detail");
                return !e.target().equals("forbidden");
            }, (i, e, progress) -> {
                writes.add(e.target());
                return Tool.Result.next(new Observation.Output("ok"));
            });

    private HarnessBuilder builder(Decision decision) {
        return builder(decision, review);
    }

    private HarnessBuilder builder(Decision decision, ReviewSpec<? super Edit> spec) {
        return Harness.builder().standardApprovals().workspace(ctx -> ctx.communication(channel))
                .tool(tool, SERIAL, spec).maxCallsPerTurn(8).maxToolCalls(8).maxTurns(2)
                .traceLevel(TraceLevel.TOOLS).observe(e -> {
                    if (e instanceof RunEvent.ToolFinished finished) events.add(finished);
                }).decisions(thenFinish(decision, "ok"));
    }

    private RunResult reviewed(HarnessBuilder builder, Approval policy) {
        var h = builder.approvalMode("review", "Reviewer", "review", request -> {
            reviews++;
            return policy.review(request);
        }).build();
        try (var s = h.conversation()) { return s.prompt(TASK).approvalMode("review").result(); }
    }

    @Test void approvalAndExecutionShareOnePrivateCommandAndRejectCallerSubstitution() {
        var command = new Edit("private-version", "preview");
        var preparations = new AtomicInteger();
        var edit = Tool.prepared(spec("edit", "Save draft"), i -> true, i -> {
            preparations.incrementAndGet();
            return Optional.of(command);
        }, (i, captured, progress) -> {
            assertSame(command, captured);
            writes.add(captured.target());
            return Tool.Result.next(new Observation.Output("ok"));
        });
        var builder = Harness.builder().standardApprovals().workspace(ctx -> ctx.communication(channel))
                .tool(edit, SERIAL, review).decisions(thenFinish(useTool("id", "edit"), "ok"));
        var result = reviewed(builder, request -> request.decide(item -> {
            assertEquals(new Diff("preview"), item.material(Diff.class).orElseThrow());
            return ALLOW;
        }));
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of("private-version"), writes);
        assertEquals(1, preparations.get());
        assertEquals(NEEDS_INPUT, builder.build().run(TASK).result().status());
        assertSame(command, saved.get(0).items().get(0).command().orElseThrow().input(Edit.class).orElseThrow());
        var invalid = builder.decisions(thenFinish(edit(9), "ok")).build().run(TASK).result();
        assertEquals(Observation.Status.INVALID_ARGUMENTS, invalid.observations().get(0).status());
        var denied = builder.decisions(thenFinish(useTool("id", "edit"), "ok"))
                .toolPolicy(i -> false).build().run(TASK).result();
        assertEquals(Observation.Status.DENIED, denied.observations().get(0).status());
        assertEquals(2, preparations.get());
        assertEquals(1, writes.size());
    }

    @Test void threeReadsAndThreeEditsUseTwoDecisionsAndOneHostReceipt() {
        var calls = new ArrayList<TurnBudget>();
        var reads = new AtomicInteger();
        var reader = Tool.of(spec("read", "Read"), i -> true, i -> {
            reads.incrementAndGet();
            return "draft";
        });
        var model = new DecisionSource() {
            @Override public Decision decide(TurnRequest r) { return fail(); }
            @Override public Decision decide(TurnRequest r, TurnBudget budget) {
                calls.add(budget);
                if (r.turn() == 1) return Decision.batch(useTool("r1", "read").call(),
                        useTool("r2", "read").call(), useTool("r3", "read").call());
                assertEquals(3, r.observations().size());
                return edits(3).withMetadata("usage");
            }
        };
        var h = builder(edit(0)).decisions(model).tool(reader, PARALLEL, ReviewSpec.of(LOW))
                .maxTurns(2).maxCallsPerTurn(3).maxToolCalls(6).maxConcurrency(2).build();
        RunResult result;
        try (var s = h.conversation()) {
            var job = s.prompt(TASK);
            result = job.result();
            assertSame(result, job.result());
        }
        assertEquals(List.of(new TurnBudget(2, 6, 3), new TurnBudget(1, 3, 3)), calls);
        assertEquals(3, reads.get());
        assertEquals(NEEDS_INPUT, result.status());
        assertEquals("private-receipt", result.pauseReference().orElseThrow());
        assertEquals(List.of("usage"), result.metadata(String.class));
        assertEquals(3, result.observations().size());
        assertEquals(3, authorized);
        assertTrue(writes.isEmpty());
        assertEquals(1, saved.size());
        assertEquals(6, events.size());
        for (int i = 0; i < 3; i++) {
            var item = saved.get(0).items().get(i);
            assertEquals(PENDING, item.decision());
            assertEquals(i, item.index());
            assertEquals(edit(i).data().value(), item.command().orElseThrow().input(Edit.class).orElseThrow());
            var event = events.get(3 + i);
            assertEquals(RunEvent.ToolOutcome.NOT_STARTED, event.outcome());
            assertEquals(i, event.index());
            assertTrue(event.observationStatus().isEmpty());
        }
        for (var text : List.of(result.toString(), saved.toString(), saved.get(0).items().toString(), events.toString())) {
            assertFalse(text.contains("private-"));
            assertFalse(text.contains("diff-"));
        }
    }

    @Test void highRiskFullAccessNeverProjectsReviewsOrCreatesAPendingRecord() {
        var h = builder(edit(0)).build();
        try (var s = h.conversation()) {
            assertEquals(COMPLETED, s.prompt(TASK).approvalMode("full-access").result().status());
            assertEquals(0, projected);
            assertTrue(saved.isEmpty());
            assertEquals(NEEDS_INPUT, s.prompt(TASK).result().status());
            assertEquals(1, saved.size());
            assertThrows(IllegalStateException.class, () -> s.prompt(TASK).approvalMode("full-access").result());
            s.recordToolResults("private-receipt", List.of(ToolOutcome.denied(0, "Declined")));
            assertEquals(COMPLETED, s.prompt(TASK).approvalMode("full-access").result().status());
        }
        assertEquals(3, authorized);
        assertEquals(1, projected);
        assertEquals(1, saved.size());
        assertEquals(List.of("private-0", "private-0"), writes);
    }

    @Test void exposingADiffDoesNotAuthorizeSavingTheCommand() {
        var materialOnly = ReviewSpec.of(HIGH).material(Edit::text);
        var waiting = reviewed(builder(edit(0), materialOnly), request -> {
            var item = request.items().get(0);
            assertEquals("diff-0", item.material(String.class).orElseThrow());
            assertTrue(item.material(Edit.class).isEmpty());
            return request.decide(i -> PENDING);
        });
        assertEquals(REJECTED, waiting.status());
        assertTrue(saved.isEmpty());
        assertTrue(writes.isEmpty());

        var direct = reviewed(builder(edit(1), materialOnly), request -> request.decide(i -> ALLOW));
        assertEquals(COMPLETED, direct.status());
        assertEquals(List.of("private-1"), writes);
    }

    @Test void explicitHandoffCanKeepTheCommandEntirelyOutOfReview() {
        var risk = ReviewSpec.of(HIGH);
        var hostOnly = risk.allowInputHandoff();
        var result = reviewed(builder(edit(0), hostOnly), request -> {
            var item = request.items().get(0);
            assertEquals(HIGH, item.risk());
            assertTrue(item.material(Object.class).isEmpty());
            return request.decide(i -> PENDING);
        });
        assertEquals(NEEDS_INPUT, result.status());
        assertEquals(edit(0).data().value(), saved.get(0).items().get(0).command().orElseThrow()
                .input(Edit.class).orElseThrow());
        assertEquals(REJECTED, builder(edit(1), risk).build().run("x").result().status());
        assertEquals(1, saved.size());
        assertTrue(writes.isEmpty());
    }

    @Test void bothWorkspaceRegistrationsInferTheCommandAndKeepTheProjectionOnHandoff() {
        var staticTools = Workspace.builder().tool(tool, SERIAL,
                ReviewSpec.of(HIGH).material(Edit::text).allowInputHandoff()).communication(c -> channel).build();
        Workspace dynamicTools = c -> {
            c.communication(channel);
            c.tool(tool, SERIAL, ReviewSpec.of(HIGH).allowInputHandoff().material(e -> e.text()));
        };
        for (var workspace : List.of(staticTools, dynamicTools)) {
            var setup = Harness.builder().decisions(thenFinish(edit(0), "ok")).standardApprovals().workspace(workspace);
            var result = reviewed(setup, request -> {
                assertEquals("diff-0", request.items().get(0).material(String.class).orElseThrow());
                return request.decide(i -> PENDING);
            });
            assertEquals(NEEDS_INPUT, result.status());
        }
        assertEquals(2, saved.size());
        assertTrue(writes.isEmpty());
    }

    @Test void invalidInputNeverReachesMaterialAndBrokenProjectionNeverDispatches() {
        var invalid = useTool("bad", "edit").withInput("not an edit");
        var result = reviewed(builder(invalid), r -> fail("invalid input was reviewed"));
        assertEquals(Observation.Status.INVALID_ARGUMENTS, result.observations().get(0).status());
        assertEquals(0, authorized);
        assertEquals(0, projected);
        var failed = reviewed(builder(edit(0), ReviewSpec.of(HIGH).material(e -> {
            throw new IllegalArgumentException(e.target());
        })), r -> fail("no review material"));
        assertEquals(RUNTIME_FAILED, failed.status());
        assertFalse(failed.toString().contains("private-0"));
        assertTrue(saved.isEmpty());
        assertTrue(writes.isEmpty());
    }

    @Test void pendingHoldsEvenAllowedItemsAndExcludesUnsafePositionsFromTheReceipt() {
        var calls = new ArrayList<>(edits(5).calls());
        calls.set(2, useTool("p2", "edit").withInput(new Edit("forbidden", "secret")));
        var result = reviewed(builder(new Decision.Batch(calls)), r -> {
            assertEquals(List.of(0, 1, 3, 4), r.items().stream().map(ApprovalItem::index).toList());
            for (var item : r.items()) {
                assertTrue(item.material(Edit.class).isEmpty());
                assertEquals("diff-" + item.index(), item.material(Diff.class).orElseThrow().change());
                assertFalse(item.toString().contains("diff-"));
            }
            return r.match(List.of(new Answer(4, DENY), new Answer(3, PENDING),
                    new Answer(0, ALLOW), new Answer(1, PENDING)));
        });
        assertEquals(NEEDS_INPUT, result.status());
        assertEquals(5, authorized);
        assertEquals(4, projected);
        assertEquals(1, reviews);
        assertEquals(1, saved.size());
        var items = saved.get(0).items();
        assertEquals(List.of(ALLOW, PENDING, DENY, PENDING, DENY),
                items.stream().map(PendingBatch.Item::decision).toList());
        assertEquals(List.of(true, true, false, true, false),
                items.stream().map(i -> i.command().isPresent()).toList());
        assertEquals(List.of("p2", "p4"), result.observations().stream().map(o -> o.call().id()).toList());
        assertTrue(events.stream().allMatch(e -> e.outcome() == RunEvent.ToolOutcome.NOT_STARTED));
        assertTrue(writes.isEmpty());
    }

    @Test void sparseOutOfOrderResponsesPreserveTheOriginalHistoryAndNeverReauthorize() {
        var hidden = Tool.of(spec("hidden", "private"), i -> fail(), i -> fail());
        var calls = new Decision.Batch(List.of(edit(0), useTool("1", "missing"), useTool("2", "hidden"),
                useTool("3", "edit").withInput(17), edit(4), useTool("5", "edit", Map.of("bad", "x")),
                useTool("6", "edit").withInput(new Edit("error", "x")), edit(7)));
        var result = reviewed(builder(calls).tool(hidden, SINGLE, ReviewSpec.of(LOW))
                .workspace(c -> c.contribute(v -> v.disable("hidden"))), r -> {
            assertEquals(List.of(0, 4, 7), r.items().stream().map(ApprovalItem::index).toList());
            return r.match(List.of(new Answer(7, ALLOW), new Answer(0, DENY), new Answer(4, ALLOW)));
        });
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of("private-4", "private-7"), writes);
        assertEquals(4, authorized);
        assertEquals(1, reviews);
        assertEquals(List.of("DENIED", "DENIED", "DENIED", "INVALID_ARGUMENTS", "SUCCESS", "INVALID_ARGUMENTS",
                "FAILED", "SUCCESS"), result.observations().stream().map(o -> o.status().name()).toList());
        assertEquals(RunResult.Failure.Source.TOOL_AUTHORIZATION, result.failure().orElseThrow().source());
        assertFalse(result.toString().contains("private-detail"));
        assertTrue(saved.isEmpty());
    }

    @Test void stopAfterBusinessAuthorizationFailurePreventsAllReviewAndDispatch() {
        var calls = new Decision.Batch(List.of(edit(0), useTool("1", "edit").withInput(new Edit("error", "x")), edit(2)));
        var result = reviewed(builder(calls).stopOnToolFailure(), r -> fail());
        assertEquals(RUNTIME_FAILED, result.status());
        assertEquals(RunResult.Failure.Source.TOOL_AUTHORIZATION, result.failure().orElseThrow().source());
        assertEquals(2, authorized);
        assertTrue(writes.isEmpty());
        assertEquals(0, reviews);
    }

    @Test void noCandidatesAndStructuralFailuresDoNotReview() {
        assertEquals(COMPLETED, reviewed(builder(useTool("x", "hidden")), r -> fail()).status());
        assertEquals(DUPLICATE_CALL, reviewed(builder(new Decision.Batch(List.of(edit(0), edit(0))))
                .maxCallsPerTurn(1), r -> fail()).status());
        assertEquals(TOOL_LIMIT, reviewed(builder(edits(2)).maxToolCalls(1), r -> fail()).status());
        var single = Tool.of(spec("solo", "solo"), i -> fail(), i -> fail());
        assertEquals(REJECTED, reviewed(builder(new Decision.Batch(List.of(edit(0), useTool("s", "solo"))))
                .tool(single, SINGLE, ReviewSpec.of(LOW)), r -> fail()).status());
        assertEquals(0, reviews);
        assertEquals(0, authorized);
    }

    @Test void wrongCountIndexDuplicateNullAndStaleDecisionsFailClosed() {
        var stale = new AtomicReference<ApprovalResult>();
        for (Approval policy : List.<Approval>of(r -> r.match(List.of(new Answer(0, ALLOW))),
                r -> r.match(List.of(new Answer(0, ALLOW), new Answer(0, PENDING))),
                r -> r.match(List.of(new Answer(0, ALLOW), new Answer(2, ALLOW))),
                r -> null, r -> r.decide(i -> null), r -> { throw new SecurityException("private-detail"); },
                r -> { stale.set(r.decide(i -> ALLOW)); return null; }, r -> stale.get())) {
            var result = reviewed(builder(edits(2)), policy);
            assertEquals(RUNTIME_FAILED, result.status());
            assertFalse(result.toString().contains("private-detail"));
            assertTrue(result.observations().isEmpty());
        }
        assertTrue(writes.isEmpty());
        assertTrue(saved.isEmpty());
    }

    @Test void missingChannelInvalidReceiptAndNonPortableInputsDoNotPartiallyExecute() {
        assertEquals(DENIED, builder(edit(0)).workspace(c -> {}).build().run("x").result().status());
        for (var value : List.of(" ", "throw")) {
            save = b -> {
                if (value.equals("throw")) throw new IllegalStateException("private-detail");
                return Optional.of(value);
            };
            var result = builder(edit(0)).build().run("x").result();
            assertEquals(RUNTIME_FAILED, result.status());
            assertTrue(result.pauseReference().isEmpty());
        }
        saved.clear();
        var privateTool = Tool.bound(spec("private", "Call"), String.class, s -> true, (i, s) -> true,
                (i, s, p) -> fail());
        var calls = new Decision.Batch(List.of(edit(0), useTool("2", "private").withInput("secret")));
        assertEquals(REJECTED, builder(calls).tool(privateTool, SERIAL, ReviewSpec.of(LOW)).build().run("x").result().status());
        assertEquals(REJECTED, reviewed(builder(edits(2)), r -> r.match(List.of(new Answer(0, PENDING),
                new Answer(1, PENDING, Optional.of("other"))))).status());
        assertTrue(saved.isEmpty());
        assertTrue(writes.isEmpty());
    }

    @Test void cancellationDuringReviewOrHandoffNeverDispatchesAndALateReceiptSurvives() {
        var result = reviewed(builder(edit(0)), r -> {
            cancelled.set(true);
            assertTrue(r.cancelled().getAsBoolean());
            return r.decide(i -> ALLOW);
        });
        assertEquals(CANCELLED, result.status());
        cancelled.set(false);
        save = b -> { cancelled.set(true); return Optional.of("late"); };
        result = builder(edit(0)).build().run("x").result();
        assertEquals(CANCELLED, result.status());
        assertEquals("late", result.pauseReference().orElseThrow());
        assertTrue(writes.isEmpty());
        assertTrue(result.observations().isEmpty());
    }

    @Test void directPlanningHintNeverOverridesActualPolicyAndAChangedTargetStopsDispatch() {
        var active = new AtomicReference<>("private-v1");
        var policy = new Approval() {
            @Override public ApprovalHint describe(ApprovalTool t) { return ApprovalHint.DIRECT; }
            @Override public ApprovalResult review(ApprovalRequest r) {
                active.set("private-v2");
                return r.decide(i -> ALLOW);
            }
        };
        var h = builder(edit(0)).approvalMode("custom", "Review", "custom", policy)
                .workspace(c -> c.contribute(v -> v.target("edit", active.get()))).build();
        try (var s = h.conversation()) {
            var result = s.prompt(TASK).approvalMode("custom").result();
            assertEquals(Observation.Status.DENIED, result.observations().get(0).status());
            assertFalse(result.toString().contains("private-"));
            assertTrue(writes.isEmpty());
        }
    }

    @Test void handoffRejectsChangedGrantAndKeepsTheHostTargetPrivateOnSuccess() {
        var active = new AtomicReference<>("private-v1");
        var setup = builder(edit(0)).workspace(c -> {
            c.communication(channel);
            c.contribute(v -> v.target("edit", active.get()));
        });
        var result = reviewed(setup, r -> {
            active.set("private-v2");
            return r.decide(i -> PENDING);
        });
        assertEquals(DENIED, result.status());
        assertTrue(saved.isEmpty());
        var waiting = setup.build().run("x").result();
        assertEquals(NEEDS_INPUT, waiting.status());
        assertEquals("private-v2", saved.get(0).items().get(0).command().orElseThrow().target().orElseThrow());
        assertFalse(waiting.toString().contains("private-"));
    }

    @Test void allDeniedPositionsStillSpendTheirReservedBudgetAndNeverReachTheHandler() {
        var result = reviewed(builder(edits(2)).maxToolCalls(2).decisions(r -> r.turn() == 1 ? edits(2) : edit(2)),
                r -> r.decide(i -> DENY));
        assertEquals(TOOL_LIMIT, result.status());
        assertEquals(2, result.observations().size());
        assertEquals(1, reviews);
        assertTrue(writes.isEmpty());
    }

    @Test void aHostCanRoutePendingItemsTogetherAndKeepTheChannelPrivate() {
        var result = reviewed(builder(edits(2)), r -> r.match(List.of(
                new Answer(0, PENDING, Optional.of("private-route")),
                new Answer(1, PENDING, Optional.of("private-route")))));
        assertEquals(NEEDS_INPUT, result.status());
        assertEquals("private-route", saved.get(0).items().get(0).channel().orElseThrow());
        assertFalse(saved.get(0).items().toString().contains("private-route"));
        assertFalse(result.toString().contains("private-route"));
    }
}
