package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.core.CompletionChecks;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ToolOutcomeTest {
    private static final Tool.Spec READ = new Tool.Spec("read", "Read draft", Map.of());
    private static final Tool.Spec PROPOSE = new Tool.Spec("propose", "Request approval", Map.of());
    private static final Tool.Spec PREVIEW = new Tool.Spec("preview", "Prepare replacement", Map.of());
    private static final String REFERENCE = "private-approval-8342";
    private static final Role AUTHOR = new Role("author", "", Set.of(PREVIEW.name()), Set.of("draft"), Set.of("draft"));
    private static final Role EDITOR = new Role("editor", "", Set.of(), Set.of("draft"), Set.of());

    private static Decision.Use use(Tool.Spec spec) {
        return new Decision.Use(new Tool.Call(spec.name(), spec.name(), Map.of()));
    }

    private static void assertPrivateReference(RunResult result) {
        assertEquals(REFERENCE, result.pauseReference().orElseThrow());
        assertFalse(result.toString().contains(REFERENCE));
        assertFalse(result.message().contains(REFERENCE));
        assertFalse(result.trace().toString().contains(REFERENCE));
        assertFalse(result.observations().toString().contains(REFERENCE));
        result.observations().forEach(item -> assertFalse(item.describe().contains(REFERENCE)));
    }

    @Test void readThenPauseConsumesOnlyTwoDecisionsAndTwoBudgetChecks() {
        var checks = new ArrayList<Integer>();
        var calls = new ArrayList<Integer>();
        var proposals = new AtomicInteger();
        var harness = Harness.builder().maxTurns(2)
                .requestBudget(100, 10, request -> {
                    checks.add(request.turn());
                    return 90;
                })
                .tool(Tool.responding(READ, i -> true, (i, progress) -> Tool.Result.next(new Observation.Output("draft"))))
                .tool(Tool.responding(PROPOSE, i -> true, (i, progress) -> {
                    proposals.incrementAndGet();
                    var pause = Tool.Result.pause(REFERENCE);
                    assertFalse(pause.toString().contains(REFERENCE));
                    return pause;
                }))
                .model(request -> {
                    calls.add(request.turn());
                    if (request.turn() == 1) return use(READ);
                    assertEquals("draft", request.observations().get(0).text());
                    return use(PROPOSE);
                }).build();

        var result = harness.run("revise");
        assertEquals(NEEDS_INPUT, result.status());
        assertPrivateReference(result);
        assertTrue(result.committedVersion().isEmpty());
        assertEquals(List.of(1, 2), checks);
        assertEquals(List.of(1, 2), calls);
        assertEquals(2, result.trace().size());
        assertEquals(1, proposals.get());
    }

    @Test void anOrdinaryQuestionHasNoReferenceEvenAfterAPauseInTheSameSession() {
        var harness = Harness.builder().maxTurns(1)
                .tool(Tool.responding(PROPOSE, i -> true, (i, progress) -> Tool.Result.pause(REFERENCE)))
                .model(r -> r.tools().isEmpty() ? new Decision.Ask("Which draft?") : use(PROPOSE))
                .workspace(c -> c.contribute(view -> {
                    if (view.task().equals("clarify")) view.disable(PROPOSE.name());
                })).build();
        try (var session = harness.open()) {
            assertPrivateReference(session.run("approve"));
            var question = session.run("clarify");
            assertEquals(NEEDS_INPUT, question.status());
            assertEquals("Which draft?", question.message());
            assertTrue(question.pauseReference().isEmpty());
        }
    }

    @Test void cancellationAfterProposalPreservesTheReceiptWithoutReportingSuccessOrRetrying() {
        var cancelled = new AtomicBoolean();
        var proposals = new AtomicInteger();
        var result = Harness.builder().workspace(c -> c.communication(new Communication() {
                    @Override public boolean cancelled() { return cancelled.get(); }
                }))
                .tool(Tool.responding(PROPOSE, i -> true, (i, progress) -> {
                    proposals.incrementAndGet();
                    cancelled.set(true);
                    return Tool.Result.pause(REFERENCE);
                }))
                .model(r -> use(PROPOSE)).build().run("propose");
        assertEquals(CANCELLED, result.status());
        assertPrivateReference(result);
        assertTrue(result.committedVersion().isEmpty());
        assertEquals(1, proposals.get());
        assertEquals(1, result.trace().size());
    }

    private static Tool preview(String draft) {
        return Tool.responding(PREVIEW, i -> true, (i, progress) ->
                Tool.Result.complete(new Decision.Finish("private preview", Map.of("draft", draft))));
    }

    @Test void directCompletionInTheLastTurnStillChecksAcceptanceAndWriteAccess() {
        var builder = Harness.builder().model(r -> use(PREVIEW)).tool(preview("revised")).maxTurns(1);
        var accepted = builder.runtime((task, tools) -> List.of(
                new HarnessRuntime.Stage(AUTHOR, task, CompletionChecks.publishes("draft")))).build().run("revise");
        assertEquals(COMPLETED, accepted.status());
        assertEquals("private preview", accepted.message());
        assertEquals(1, accepted.committedVersion().orElseThrow());
        assertEquals(1, accepted.trace().size());
        assertTrue(accepted.pauseReference().isEmpty());

        var readOnly = new Role("reviewer", "", Set.of(PREVIEW.name()), Set.of("draft"), Set.of());
        var denied = builder.runtime(HarnessRuntime.sequence(readOnly)).build().run("review");
        assertEquals(DENIED, denied.status());
        assertTrue(denied.committedVersion().isEmpty());
        assertFalse(denied.message().contains("private preview"));
    }

    @Test void onlyAcceptedToolChangesReachTheNextStage() {
        var reviews = new AtomicInteger();
        var team = Harness.builder().maxTurns(2)
                .workspace(c -> {
                    c.tool(preview(c.input(String.class)));
                    c.data(ContextAssembler.artifact("draft", 1, false));
                })
                .runtime((task, tools) -> List.of(
                        new HarnessRuntime.Stage(AUTHOR, task, CompletionChecks.publishes("draft")),
                        new HarnessRuntime.Stage(EDITOR, "review")))
                .model(r -> {
                    if (r.context().roleId().equals(AUTHOR.id())) return use(PREVIEW);
                    reviews.incrementAndGet();
                    assertTrue(r.observations().isEmpty());
                    assertFalse(r.context().blocks().toString().contains("private preview"));
                    assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("draft") && b.text().equals("revised")));
                    return new Decision.Finish("approved");
                }).build();
        try (var blank = team.open(" "); var revised = team.open("revised")) {
            var rejected = blank.run("revise");
            assertEquals(REJECTED, rejected.status());
            assertTrue(rejected.committedVersion().isEmpty());
            assertFalse(rejected.message().contains("private preview"));
            assertEquals(0, reviews.get());

            var accepted = revised.run("revise");
            assertEquals(COMPLETED, accepted.status());
            assertEquals("approved", accepted.message());
            assertEquals(1, reviews.get());
        }
    }

    @Test void previewIsDeliveredAsATypedValueOnlyAfterAcceptance() {
        record Edit(String text) {}
        var tool = Tool.responding(PREVIEW, i -> true, (i, progress) ->
                Tool.Result.complete(new Decision.Finish("ready").withValue(new Edit("private edit")).withMetadata(2)));
        var cancelled = new AtomicBoolean();
        var builder = Harness.builder().tool(tool).maxTurns(1).model(r -> use(PREVIEW).withMetadata(1))
                .workspace(c -> c.communication(new Communication() {
                    @Override public boolean cancelled() { return cancelled.get(); }
                }));
        var success = builder.build().run("preview");
        assertEquals(List.of(1, 2), success.metadata(Integer.class));
        assertEquals(new Edit("private edit"), success.value(Edit.class).orElseThrow());
        assertFalse(success.toString().contains("private edit"));
        var stopped = builder.runtime((task, tools) -> List.of(new HarnessRuntime.Stage(AUTHOR, task, (r, finish) -> {
            assertTrue(finish.value(Edit.class).isPresent());
            cancelled.set(true);
            return false;
        }))).build().run("preview");
        assertEquals(CANCELLED, stopped.status());
        assertTrue(stopped.value(Edit.class).isEmpty());
    }
}
