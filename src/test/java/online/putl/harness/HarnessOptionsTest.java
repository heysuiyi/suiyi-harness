package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.config.ResolvedHarnessOptions;
import online.putl.harness.config.ToolFailurePolicy;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static online.putl.harness.config.ToolFailurePolicy.*;
import static online.putl.harness.config.TraceLevel.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class HarnessOptionsTest {
    private static final Tool.Spec READ = new Tool.Spec("read", "Read", Map.of());
    private static final Decision.Use USE = new Decision.Use(new Tool.Call("id", "read", Map.of()));

    @Test void emptyOptionsPreserveTheLegacyDefaultsAndMinimalInput() {
        var empty = HarnessOptions.builder().build();
        assertTrue(empty.tools().maxToolCalls().isEmpty());
        assertTrue(empty.runtime().maxConflictReplans().isEmpty());
        var thread = Thread.currentThread();
        var builder = new Harness.Builder().model(request -> {
            assertSame(thread, Thread.currentThread());
            assertTrue(request.tools().isEmpty());
            assertEquals(List.of("Hi", "turn=1/16"), request.messages().stream()
                    .map(ContextAssembler.Block::text).toList());
            return new Decision.Finish("ok");
        });
        var old = builder.build();
        var configured = builder.options(empty).build();
        var defaults = new ResolvedHarnessOptions(new ResolvedHarnessOptions.Runtime(16, 1),
                new ResolvedHarnessOptions.Tools(1, 16, 1, CONTINUE),
                new ResolvedHarnessOptions.Context(65_536), new ResolvedHarnessOptions.Observation(TOOLS));
        assertEquals(defaults, old.resolvedOptions());
        assertEquals(defaults, configured.resolvedOptions());
        assertEquals(1, configured.run("Hi").trace().size());
        assertEquals(old.run("Hi").trace(), configured.run("Hi").trace());
    }

    @Test void instanceWinsRegardlessOfOrderAndOnlyAnAbsentTotalFollowsTurns() {
        var app = HarnessOptions.builder().runtime(r -> r.maxTurns(8).maxConflictReplans(0))
                .tools(t -> t.maxCallsPerTurn(3)).tools(t -> t.maxConcurrency(2).failurePolicy(STOP))
                .context(c -> c.maxContextUnits(400)).observation(o -> o.traceLevel(LIFECYCLE));
        var implicit = app.build();
        var explicit = app.tools(t -> t.maxToolCalls(12)).build();
        for (var layer : List.of(implicit, explicit)) {
            var first = Harness.builder().model(r -> fail()).options(layer)
                    .maxTurns(4).failurePolicy(CONTINUE).traceLevel(TOOLS).build().resolvedOptions();
            var second = Harness.builder().model(r -> fail()).maxTurns(4).failurePolicy(CONTINUE)
                    .traceLevel(TOOLS).options(layer).build().resolvedOptions();
            assertEquals(first, second);
            assertEquals(new ResolvedHarnessOptions.Runtime(4, 0), first.runtime());
            assertEquals(new ResolvedHarnessOptions.Tools(3, layer == implicit ? 4 : 12, 2, CONTINUE), first.tools());
            assertEquals(400, first.context().maxContextUnits());
            assertEquals(TOOLS, first.observation().traceLevel());
        }
        assertTrue(implicit.tools().maxToolCalls().isEmpty());
        assertEquals(8, implicit.resolve().tools().maxToolCalls());
        assertEquals(STOP, implicit.resolve().tools().failurePolicy());
        assertEquals(LIFECYCLE, implicit.resolve().observation().traceLevel());
    }

    @Test void repeatedLayersMergeByExplicitFieldAndSettersRemainReversible() {
        var first = HarnessOptions.builder().runtime(r -> r.maxTurns(8).maxConflictReplans(0))
                .tools(t -> t.failurePolicy(STOP).maxCallsPerTurn(3)).build();
        var next = HarnessOptions.builder().runtime(r -> r.maxTurns(7))
                .tools(t -> t.maxConcurrency(2)).build();
        var builder = Harness.builder().model(r -> r.turn() == 1 ? USE : new Decision.Finish("recovered"))
                .tool(new Tool(READ, i -> true, i -> { throw new IllegalStateException(); }))
                .options(first).options(next)
                .options(HarnessOptions.builder().build());
        var a = builder.build();
        var b = builder.options(HarnessOptions.builder().tools(t -> t.failurePolicy(CONTINUE)).build()).build();
        assertEquals(new ResolvedHarnessOptions.Runtime(7, 0), a.resolvedOptions().runtime());
        assertEquals(new ResolvedHarnessOptions.Tools(3, 7, 2, STOP), a.resolvedOptions().tools());
        assertEquals(first.withOverrides(next).resolve(), a.resolvedOptions());
        assertEquals(CONTINUE, b.resolvedOptions().tools().failurePolicy());
        var stopped = builder.stopOnToolFailure().options(next).build();
        var resumed = builder.failurePolicy(CONTINUE).options(first).build();
        for (var h : List.of(a, stopped)) {
            assertEquals(STOP, h.resolvedOptions().tools().failurePolicy());
            assertEquals(RUNTIME_FAILED, h.run("read").status());
        }
        for (var h : List.of(b, resumed)) {
            assertEquals(CONTINUE, h.resolvedOptions().tools().failurePolicy());
            assertEquals(COMPLETED, h.run("read").status());
        }
    }

    @Test void invalidValuesFailAtTheSetterWithTheFieldPath() {
        assertField("runtime.maxTurns", () -> HarnessOptions.builder().runtime(r -> r.maxTurns(-1)));
        assertField("runtime.maxConflictReplans", () -> Harness.builder().maxConflictReplans(-1));
        assertField("tools.maxConcurrency", () -> HarnessOptions.builder().tools(t -> t.maxConcurrency(0)));
        assertField("tools.maxToolCalls", () -> Harness.builder().maxToolCalls(0));
        assertField("tools.maxCallsPerTurn", () -> Harness.builder().maxCallsPerTurn(0));
        assertField("context.maxContextUnits", () -> Harness.builder().contextBudget(0));
        assertThrows(NullPointerException.class, () -> Harness.builder().options(null));
        assertThrows(NullPointerException.class, () -> Harness.builder().failurePolicy(null));
        assertThrows(NullPointerException.class, () -> Harness.builder().traceLevel(null));
    }

    private static void assertField(String field, Runnable action) {
        assertTrue(assertThrows(IllegalArgumentException.class, action::run).getMessage().contains(field));
    }

    @Test void builtInstancesAndConcurrentRunsNeverShareAllowance() throws Exception {
        var barrier = new CyclicBarrier(2);
        var builder = Harness.builder().tool(new Tool(READ, i -> true, i -> {
            barrier.await(5, TimeUnit.SECONDS);
            return "ok";
        })).model(r -> r.turn() == 1 ? USE : new Decision.Finish("done"));
        var small = builder.maxTurns(1).build();
        var large = builder.maxTurns(2).build();
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (var other : List.of(small, large, large)) {
                var left = pool.submit(() -> small.run("left").status());
                var right = pool.submit(() -> other.run("right").status());
                assertEquals(TURN_LIMIT, left.get(8, TimeUnit.SECONDS));
                assertEquals(other == small ? TURN_LIMIT : COMPLETED, right.get(8, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void failurePolicyOnlyAppliesToFailedToolObservations() {
        for (var policy : ToolFailurePolicy.values()) {
            for (var failure : List.of("guard", "authorization", "handler", "denyGuard", "denyTool")) {
                var options = HarnessOptions.builder().tools(t -> t.failurePolicy(policy)).build();
                var result = Harness.builder().options(options).workspace(c -> c.guard(i -> {
                    if (failure.equals("guard")) throw new IllegalStateException();
                    return !failure.equals("denyGuard");
                })).tool(new Tool(READ, i -> {
                    if (failure.equals("authorization")) throw new IllegalStateException();
                    return !failure.equals("denyTool");
                }, i -> {
                    assertEquals("handler", failure);
                    throw new IllegalStateException("private");
                })).model(r -> r.turn() == 1 ? USE : new Decision.Finish("done")).build().run("test");
                if (failure.equals("guard")) {
                    assertEquals(RUNTIME_FAILED, result.status());
                    assertTrue(result.observations().isEmpty());
                } else {
                    boolean denied = failure.startsWith("deny");
                    assertEquals(denied ? Observation.Status.DENIED : Observation.Status.FAILED,
                            result.observations().get(0).status());
                    assertEquals(denied || policy == CONTINUE ? COMPLETED : RUNTIME_FAILED, result.status());
                }
                assertEquals(result.status() == COMPLETED ? 2 : 1, result.trace().size());
            }
        }
    }

    @Test void filteringDiagnosticsPreservesBothStagesAndTheirDelivery() {
        var events = new ArrayList<RunEvent>();
        var author = new Role("author", "", Set.of("read"));
        var reviewer = new Role("reviewer", "", Set.of());
        var builder = Harness.builder().maxTurns(3).runtime(HarnessRuntime.sequence(author, reviewer))
                .tool(new Tool(READ, i -> true, i -> "ok")).model(request -> {
                    if (!request.tools().isEmpty() && request.turn() == 1) return USE.withMetadata(1);
                    return new Decision.Finish("done").withMetadata(2);
                }).observe(event -> {
                    events.add(event);
                    throw new IllegalStateException("diagnostic");
                });
        var detailed = builder.build();
        var lifecycle = builder.options(HarnessOptions.builder().observation(o -> o.traceLevel(LIFECYCLE))
                .build()).build();
        var all = detailed.run("test");
        assertEquals(1, events.stream().filter(RunEvent.ToolFinished.class::isInstance).count());
        events.clear();
        var filtered = lifecycle.run("test");
        assertEquals(List.of(RunEvent.Started.class, RunEvent.Finished.class,
                        RunEvent.Started.class, RunEvent.Finished.class), events.stream().map(Object::getClass).toList());
        assertEquals(List.of(2, 1), events.stream().filter(RunEvent.Finished.class::isInstance)
                .map(RunEvent.Finished.class::cast).map(RunEvent.Finished::modelCalls).toList());
        assertEquals(COMPLETED, filtered.status());
        assertEquals(all.trace(), filtered.trace());
        assertEquals(all.metadata(Integer.class), filtered.metadata(Integer.class));
        assertEquals(List.of(1, 2, 2), filtered.metadata(Integer.class));
        assertEquals(all.message(), filtered.message());
    }
}
