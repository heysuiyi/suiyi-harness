package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.client.StreamingDecisionSource;
import online.putl.harness.client.TurnBudget;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.config.ToolFailurePolicy;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.PARALLEL;
import static online.putl.harness.runtime.tool.ExecutionMode.SERIAL;
import static org.junit.jupiter.api.Assertions.*;

class TurnBudgetTest {
    private static final Tool.Spec READ = new Tool.Spec("read", "Read", Map.of());

    private static Tool.Call call(String id) { return new Tool.Call(id, "read", Map.of()); }

    private static DecisionSource model(BiFunction<TurnRequest, TurnBudget, Decision> decide) {
        return new DecisionSource() {
            public Decision decide(TurnRequest request) { return fail("Missing budget"); }
            public Decision decide(TurnRequest request, TurnBudget budget) { return decide.apply(request, budget); }
        };
    }

    @Test void aSnapshotMustDescribeAReachableDecision() {
        assertThrows(IllegalArgumentException.class, () -> new TurnBudget(0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new TurnBudget(1, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> new TurnBudget(1, 1, -1));
        assertThrows(IllegalArgumentException.class, () -> new TurnBudget(1, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new TurnBudget(1, 1, 2));
        assertDoesNotThrow(() -> new TurnBudget(1, 0, 0));
    }

    @Test void budgetsCrossStagesButNotRunsAndZeroCallsStillAllowsFinishing() {
        var seen = new ArrayList<TurnBudget>();
        var author = new Role("author", "", Set.of("read"));
        var reviewer = new Role("review", "", Set.of("read"));
        var harness = Harness.builder().maxTurns(4).maxToolCalls(3).maxCallsPerTurn(3)
                .runtime(HarnessRuntime.sequence(author, reviewer))
                .tool(Tool.of(READ, i -> true, i -> "value"), SERIAL)
                .decisions(model((r, budget) -> {
                    seen.add(budget);
                    assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("@turn")
                            && b.text().contains("maxCalls=" + budget.maxCallsThisTurn())));
                    if (r.turn() == 2) return new Decision.Finish("done");
                    assertTrue(r.observations().isEmpty());
                    return r.context().roleId().equals("author") ? Decision.batch(call("a"), call("b"))
                            : new Decision.Use(call("a"));
                })).build();
        try (var session = harness.conversation()) {
            for (int run = 0; run < 2; run++) {
                assertEquals(COMPLETED, session.prompt("review").result().status());
                assertEquals(List.of(new TurnBudget(4, 3, 3), new TurnBudget(3, 1, 1),
                        new TurnBudget(2, 1, 1), new TurnBudget(1, 0, 0)), seen);
                seen.clear();
            }
        }
    }

    @Test void overriddenBudgetIsIdenticalForEstimatorAndBothKindsOfModel() {
        var options = HarnessOptions.builder().runtime(r -> r.maxTurns(4))
                .tools(t -> t.maxCallsPerTurn(3).maxToolCalls(4)).build();
        var estimated = new AtomicReference<TurnRequest>();
        var allowance = new AtomicReference<TurnBudget>();
        BiFunction<TurnRequest, TurnBudget, Decision> adapter = (r, budget) -> {
            assertSame(estimated.get(), r);
            assertSame(allowance.get(), budget);
            assertEquals(new TurnBudget(4, 2, 2), budget);
            return Decision.batch(call("a"), call("b"), call("c"));
        };
        var streaming = new StreamingDecisionSource() {
            public Decision stream(TurnRequest r, Consumer<String> emit) { return fail("Missing budget"); }
            public Decision stream(TurnRequest r, TurnBudget budget, Consumer<String> emit) {
                emit.accept("preview");
                return adapter.apply(r, budget);
            }
        };
        for (var client : List.of(model(adapter), streaming)) {
            var result = Harness.builder().maxToolCalls(2).options(options).decisions(client)
                    .tool(Tool.of(READ, i -> fail("Over budget"), i -> fail()), SERIAL)
                    .requestBudget(1, 1, r -> fail("Replaced estimator"))
                    .requestBudgetForTurn(12, 2, (r, budget) -> {
                        estimated.set(r);
                        allowance.set(budget);
                        return 10;
                    }).build().run("read").result();
            assertEquals(TOOL_LIMIT, result.status());
            assertTrue(result.observations().isEmpty());
        }
        assertInstanceOf(Decision.Batch.class, streaming.decide(estimated.get(), allowance.get()));
    }

    @Test void evidenceReadsKeepRequestOrderAndRejectTheNextOversizedBatch() {
        var options = HarnessOptions.builder().runtime(r -> r.maxTurns(4))
                .tools(t -> t.maxCallsPerTurn(3).maxToolCalls(4).maxConcurrency(2)
                        .failurePolicy(ToolFailurePolicy.STOP)).build();
        var firstPair = new CyclicBarrier(2);
        var third = new CountDownLatch(1);
        var finished = new ConcurrentLinkedQueue<String>();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var reader = Tool.of(READ, i -> true, i -> {
            String id = i.call().id();
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                if (!id.equals("c")) firstPair.await(4, TimeUnit.SECONDS);
                if (id.equals("a")) assertTrue(third.await(4, TimeUnit.SECONDS));
                finished.add(id);
                if (id.equals("c")) third.countDown();
                return id;
            } finally {
                active.decrementAndGet();
            }
        });
        var result = Harness.builder().options(options).tool(reader, PARALLEL).decisions(model((r, budget) -> {
            if (r.turn() == 1) return Decision.batch(call("a"), call("b"), call("c"));
            assertEquals(new TurnBudget(3, 1, 1), budget);
            assertEquals(List.of("a", "b", "c"), r.observations().stream().map(Observation::text).toList());
            return Decision.batch(call("d"), call("e"));
        })).build().run("inspect").result();
        assertEquals(TOOL_LIMIT, result.status());
        assertEquals(2, peak.get());
        assertEquals(List.of("b", "c", "a"), List.copyOf(finished));
    }

    @Test void omittingOlderResultsDoesNotRefundReservedCalls() {
        var result = Harness.builder().maxTurns(3).maxToolCalls(2).contextBudget(280)
                .tool(Tool.of(READ, i -> true, i -> "x".repeat(145)))
                .decisions(model((r, budget) -> {
                    assertEquals(3 - r.turn(), budget.remainingToolCalls());
                    assertEquals(r.turn() < 3 ? 1 : 0, budget.maxCallsThisTurn());
                    if (r.turn() <= 2) return new Decision.Use(call("item" + r.turn()));
                    assertEquals(List.of("@observation/1"), r.context().omitted());
                    assertEquals(1, r.observations().size());
                    return new Decision.Ask("continue?");
                })).build().run("read").result();
        assertEquals(NEEDS_INPUT, result.status());
        assertEquals(2, result.observations().size());
    }

    @Test void deniedCallsConsumeBudgetEvenWhenThereIsNoMultiCallHint() {
        var result = Harness.builder().maxToolCalls(1).tool(Tool.of(READ, i -> false, i -> fail()))
                .decisions(model((r, budget) -> {
                    assertFalse(r.messages().stream().anyMatch(b -> b.text().contains("maxCalls=")));
                    if (r.turn() == 1) return new Decision.Use(call("first"));
                    assertEquals(new TurnBudget(15, 0, 0), budget);
                    return new Decision.Use(call("second"));
                })).build().run("read").result();
        assertEquals(TOOL_LIMIT, result.status());
    }

    @Test void estimatorSelectionAndAuthorizationPrecedeDispatch() {
        var builder = Harness.builder().decisions(r -> fail("Unexpected model call"));
        assertThrows(IllegalArgumentException.class, () -> builder.requestBudgetForTurn(0, 0, (r, b) -> 0));
        assertThrows(IllegalArgumentException.class, () -> builder.requestBudgetForTurn(1, 2, (r, b) -> 0));
        assertThrows(NullPointerException.class, () -> builder.requestBudgetForTurn(1, 0, null));
        builder.requestBudgetForTurn(10, 3, (r, b) -> 8);
        assertEquals(CONTEXT_LIMIT, builder.build().run("test").result().status());
        builder.requestBudgetForTurn(10, 3, (r, b) -> fail());
        var denied = builder.workspace(c -> c.authorizingRequests(r -> false)).build();
        var legacy = builder.workspace(c -> {}).requestBudget(10, 3, r -> 8).build();
        assertEquals(DENIED, denied.run("test").result().status());
        assertEquals(CONTEXT_LIMIT, legacy.run("test").result().status());
    }
}
