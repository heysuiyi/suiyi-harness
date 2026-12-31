package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.*;
import org.junit.jupiter.api.Test;

import java.util.*;

import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class PublicationRetryTest {
    private enum Scenario { REPAIR, DUPLICATE, ERROR, IMMEDIATE, LOST_RECEIPT }
    private int decisions, attempts, writes, changes;
    private final Set<String> published = new HashSet<>();

    private Tool.Result publish(Scenario scenario, String operationId) {
        attempts++;
        if (scenario == Scenario.ERROR) throw new IllegalStateException("private cause");
        if (scenario == Scenario.IMMEDIATE && attempts == 1) return Tool.Result.conflict("Not yet ready");
        if ((scenario == Scenario.REPAIR || scenario == Scenario.DUPLICATE) && changes == 0) {
            return Tool.Result.conflict("Set a category first");
        }
        if (published.add(operationId)) {
            writes++;
            if (scenario == Scenario.LOST_RECEIPT) throw new IllegalStateException("lost response");
        }
        return Tool.Result.next(new Observation.Output("Published"));
    }

    private void run(Scenario scenario, int replans, boolean stop, int turns, int calls, int commits,
                     RunResult.Status expected) {
        var builder = Harness.builder().standardApprovals().maxTurns(5).maxToolCalls(4).maxConflictReplans(replans);
        if (stop) builder.stopOnToolFailure();
        var key = "article/version/operation";
        var harness = builder.tool(new Tool(spec("read", "Read"), i -> true, i -> "ok"),
                        ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.LOW))
                .tool(new Tool(spec("categorize", "Classify"), i -> true, i -> {
                    changes++;
                    return "updated";
                }), ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.NORMAL))
                .tool(Tool.responding(spec("publish", "Publish"), i -> true, (i, p) -> publish(scenario, key)),
                        ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.HIGH)).model(r -> {
                    decisions++;
                    assertFalse(r.toString().contains("private cause"));
                    if (r.turn() == 1) return useTool("first", "read");
                    if (r.turn() == 2) return useTool("p1", "publish");
                    if (r.turn() == 3) {
                        return switch (scenario) {
                            case REPAIR, DUPLICATE -> useTool("c", "categorize");
                            case LOST_RECEIPT -> useTool("again", "read");
                            case IMMEDIATE -> useTool("p2", "publish");
                            case ERROR -> new Decision.Ask("Check status?");
                        };
                    }
                    if (r.turn() == 4 && scenario != Scenario.IMMEDIATE) {
                        return useTool(scenario == Scenario.DUPLICATE ? "p1" : "p2", "publish");
                    }
                    return new Decision.Finish("done");
                }).build();
        try (var session = harness.open()) {
            var job = session.newRun(new TaskRequest("publish")).approvalMode("full-access");
            var result = job.run();
            assertEquals(expected, result.status());
            assertThrows(IllegalStateException.class, job::run);
        }
        assertEquals(turns, decisions);
        assertEquals(calls, attempts);
        assertEquals(commits, writes);
    }

    @Test void fixMissingCategoryThenPublish() { run(Scenario.REPAIR, 1, true, 5, 2, 1, COMPLETED); }
    @Test void noConflictBudget() { run(Scenario.REPAIR, 0, true, 2, 1, 0, CONFLICT); }
    @Test void repeatedIdAfterAnotherCall() { run(Scenario.DUPLICATE, 1, true, 4, 1, 0, DUPLICATE_CALL); }
    @Test void stopOnException() { run(Scenario.ERROR, 1, true, 2, 1, 0, RUNTIME_FAILED); }
    @Test void modelChoosesToAsk() { run(Scenario.ERROR, 1, false, 3, 1, 0, NEEDS_INPUT); }
    @Test void immediateRetryAfterKnownConflict() { run(Scenario.IMMEDIATE, 1, true, 4, 2, 1, COMPLETED); }
    @Test void recoverOriginalReceiptAfterAnotherRead() { run(Scenario.LOST_RECEIPT, 1, false, 5, 2, 1, COMPLETED); }

    @Test void transportRetryDoesNotReplayAnEarlierDispatch() {
        for (boolean recover : List.of(true, false)) {
            class Transport {
                final List<ModelRequest> sent = new ArrayList<>();

                Decision send(ModelRequest request) {
                    sent.add(request);
                    if (request.turn() == 1) return useTool("once", "save");
                    if (sent.size() == 2) throw new IllegalStateException("Connection failed before sending");
                    return new Decision.Finish("acknowledged");
                }
            }
            var transport = new Transport();
            var harness = Harness.builder().standardApprovals().tool(new Tool(spec("save", "Save"), i -> true,
                    i -> { writes++; return "saved"; }), ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.LOW))
                    .model(r -> {
                        decisions++;
                        try { return transport.send(r); }
                        catch (IllegalStateException error) {
                            if (!recover || r.cancelled().getAsBoolean()) throw error;
                            return transport.send(r);
                        }
                    }).build();
            assertEquals(recover ? COMPLETED : MODEL_FAILED, harness.run("save").status());
            assertEquals(recover ? 3 : 2, transport.sent.size());
            if (recover) assertSame(transport.sent.get(1), transport.sent.get(2));
        }
        assertEquals(2, writes);
        assertEquals(4, decisions);
    }
}
