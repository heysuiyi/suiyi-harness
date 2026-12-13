package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class HostResultTest {
    private record Draft(String note) {}
    private record Review(String feedback) {}
    private record Usage(String channel, int tokens, int window) {}

    private static final Role AUTHOR = new Role("author", "", Set.of("read"), Set.of("draft"), Set.of("draft"));
    private static final Role EDITOR = new Role("editor", "", Set.of(), Set.of("draft"), Set.of());

    @Test void deliversOnlyTheAcceptedFinalValueAndAccumulatesExplicitMetadataInCallOrder() {
        var draft = new Draft("private-author-note");
        var review = new Review("private-editor-note");
        var first = new Usage("private-route-a", 3, 8192);
        var second = new Usage("private-route-a", 7, 8192);
        var last = new Usage("private-route-b", 5, 4096);
        var read = new Tool(new Tool.Spec("read", "Read draft", Map.of()), i -> true, i -> "source");
        var team = Harness.builder().tool(read).maxTurns(3)
                .workspace(w -> w.data(ContextAssembler.artifact("draft", 1, false)))
                .runtime((task, tools) -> List.of(
                        new HarnessRuntime.Stage(AUTHOR, task, (r, f) -> f.value(Draft.class).filter(draft::equals).isPresent()),
                        new HarnessRuntime.Stage(EDITOR, task, (r, f) -> f.value(Review.class).filter(review::equals).isPresent())))
                .model(request -> {
                    assertFalse(request.toString().contains("private-"));
                    if ("editor".equals(request.context().roleId())) {
                        assertTrue(request.observations().isEmpty());
                        assertTrue(request.messages().stream().anyMatch(b -> b.text().equals("published")));
                        return new Decision.Finish("approved").withValue(review).withMetadata(last);
                    }
                    if (request.turn() == 1) {
                        return new Decision.Use(new Tool.Call("1", "read", Map.of())).withMetadata(first);
                    }
                    var finish = new Decision.Finish("ready", Map.of("draft", "published")).withValue(draft);
                    assertFalse(finish.toString().contains("private-"));
                    var decision = finish.withMetadata(second);
                    assertFalse(decision.toString().contains("private-"));
                    return decision;
                }).build();

        var result = team.run("review");
        assertEquals(COMPLETED, result.status());
        assertEquals("approved", result.message());
        assertEquals(review, result.value(Review.class).orElseThrow());
        assertTrue(result.value(Draft.class).isEmpty());
        assertFalse(result.toString().contains("private-"));
        var usage = result.metadata(Usage.class);
        assertEquals(List.of(first, second, last), usage);
        assertEquals(15, usage.stream().mapToInt(Usage::tokens).sum());
        assertEquals(4096, usage.get(usage.size() - 1).window());
        assertTrue(result.metadata(Draft.class).isEmpty());
    }

    @Test void aPassedCheckAloneCannotReleaseTheValueIfTheCommitIsDenied() {
        var result = Harness.builder().runtime(HarnessRuntime.sequence(EDITOR))
                .model(r -> new Decision.Finish("ready", Map.of("draft", "changed")).withValue(new Draft("private-note")))
                .build().run("review");
        assertEquals(DENIED, result.status());
        assertTrue(result.value(Draft.class).isEmpty());
        assertTrue(result.committedVersion().isEmpty());
    }

    @Test void cancellationDuringAcceptanceAndRejectionSuppressTheProposedValue() {
        var cancelled = new AtomicBoolean();
        var builder = Harness.builder()
                .workspace(w -> w.communication(new Communication() {
                    @Override public boolean cancelled() { return cancelled.get(); }
                }))
                .model(r -> new Decision.Finish("proposal").withValue(new Draft("private-note")));
        for (boolean cancel : List.of(false, true)) {
            var run = builder.runtime((task, tools) -> List.of(new HarnessRuntime.Stage(AUTHOR, task, (r, finish) -> {
                assertEquals("private-note", finish.value(Draft.class).orElseThrow().note());
                cancelled.set(cancel);
                return cancel;
            }))).build().run("write");
            assertEquals(cancel ? CANCELLED : REJECTED, run.status());
            assertTrue(run.committedVersion().isEmpty());
            assertTrue(run.value(Draft.class).isEmpty());
            assertFalse(run.toString().contains("private-note"));
        }
    }

    @Test void exhaustionBetweenStagesKeepsUsageButCannotDeliverAnIntermediateValue() {
        var usage = new Usage("private-route", 3, 1024);
        var result = Harness.builder().runtime(HarnessRuntime.sequence(AUTHOR, EDITOR)).maxTurns(1)
                .model(r -> new Decision.Finish("ready").withValue(new Draft("private-note")).withMetadata(usage))
                .build().run("write");
        assertEquals(TURN_LIMIT, result.status());
        assertTrue(result.trace().isEmpty());
        assertTrue(result.value(Draft.class).isEmpty());
        assertEquals(List.of(usage), result.metadata(Usage.class));
        assertFalse(result.toString().contains("private-"));
    }

    @Test void sequentialTasksInTheSameSessionHaveIndependentMetadataAndResults() {
        var usage = new Usage("private-route", 1, 1024);
        var harness = Harness.builder().model(r -> "write".equals(r.messages().get(0).text())
                ? new Decision.Finish("ready").withValue(new Draft("note")).withMetadata(usage)
                : new Decision.Ask("Which draft?").withMetadata(usage)).build();
        try (var session = harness.open()) {
            assertTrue(session.run("write").value(Draft.class).isPresent());
            var question = session.run("clarify");
            assertEquals(NEEDS_INPUT, question.status());
            assertTrue(question.value(Draft.class).isEmpty());
            assertEquals(List.of(usage), question.metadata(Usage.class));
        }
    }

    @Test void concurrentRunsOfTheSameDefinitionNeverMixResultsOrUsage() throws Exception {
        var bothReading = new CyclicBarrier(2);
        var read = new Tool(new Tool.Spec("read", "Read draft", Map.of()), i -> true, i -> {
            bothReading.await(5, TimeUnit.SECONDS);
            return "source";
        });
        var harness = Harness.builder().tool(read).model(request -> {
            String task = request.messages().get(0).text();
            if (request.turn() == 1) return new Decision.Use(new Tool.Call("1", "read", Map.of()))
                    .withMetadata(new Usage(task, 1, 1024));
            assertEquals("source", request.observations().get(0).text());
            return new Decision.Finish("ready").withValue(new Draft(task)).withMetadata(new Usage(task, 2, 1024));
        }).build();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(() -> harness.run("left"));
            var right = pool.submit(() -> harness.run("right"));
            checkRun(left.get(10, TimeUnit.SECONDS), "left");
            checkRun(right.get(10, TimeUnit.SECONDS), "right");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void checkRun(RunResult result, String task) {
        assertEquals(COMPLETED, result.status());
        assertEquals(new Draft(task), result.value(Draft.class).orElseThrow());
        assertEquals(List.of(new Usage(task, 1, 1024), new Usage(task, 2, 1024)), result.metadata(Usage.class));
    }
}
