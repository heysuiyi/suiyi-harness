package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.SERIAL;
import static org.junit.jupiter.api.Assertions.*;

class ToolConflictTest {
    private static final Tool.Spec APPLY = new Tool.Spec("apply", "Apply", Map.of());
    private static final ResourceRef FIRST = new ResourceRef("w", new ResourceId("docs", "a"),
            Optional.of("7"), Optional.empty());
    private static final TaskRequest TASK = new TaskRequest("apply", List.of(FIRST), WorkspaceFocus.EMPTY);

    private static Tool.Call call(String id) { return new Tool.Call(id, "apply", Map.of()); }

    @Test void oneReplanPerBatchAndNeverForDenialOrException() {
        var events = new ArrayList<RunEvent.ToolFinished>();
        var harness = Harness.builder().maxCallsPerTurn(3).stopOnToolFailure().observe(event -> {
            if (event instanceof RunEvent.ToolFinished e) events.add(e);
        }).tool(Tool.responding(APPLY, i -> true, (i, out) -> i.call().id().startsWith("denied")
                ? Tool.Result.denied() : Tool.Result.conflict("stale")), SERIAL)
                .model(r -> {
                    assertTrue(r.resources().sources().isEmpty());
                    return Decision.batch(call("a" + r.turn()), call("b" + r.turn()), call("denied" + r.turn()));
                }).build();
        var result = harness.run("edit");
        assertEquals(CONFLICT, result.status());
        assertEquals(2, result.trace().size());
        assertEquals(6, result.observations().size());
        assertEquals(Observation.Status.DENIED, result.observations().get(2).status());
        assertTrue(result.failure().isEmpty());
        assertEquals(6, events.size());
        assertTrue(events.stream().allMatch(e -> e.outcome() == RunEvent.ToolOutcome.RETURNED));
        var failed = Harness.builder().model(r -> new Decision.Use(call("a"))).stopOnToolFailure()
                .tool(new Tool(APPLY, i -> true, i -> { throw new ResourceConflictException(); }))
                .build().run("test");
        assertEquals(RUNTIME_FAILED, failed.status());
        assertEquals(Observation.Status.FAILED, failed.observations().get(0).status());
        assertThrows(IllegalArgumentException.class, () -> Harness.builder().maxConflictReplans(-1));
    }

    @Test void conflictBudgetSpansStagesAndResetsForNewRuns() {
        var role = new Role("actor", "", Set.of("apply"));
        var harness = Harness.builder().runtime(HarnessRuntime.sequence(role, role))
                .tool(Tool.responding(APPLY, i -> true, (i,out) -> Tool.Result.conflict("stale")))
                .model(r -> r.turn() == 1 ? new Decision.Use(call("c")) : new Decision.Finish("not applied")).build();
        for (int i = 0; i < 2; i++) {
            var result = harness.run("test");
            assertEquals(CONFLICT, result.status());
            assertEquals(1, result.trace().size());
        }
    }

    private Harness.Builder configure(ResourceProvider provider, java.util.function.Function<ResourceCall, Tool.Result> action) {
        var ws = Workspace.builder().provider("docs", b -> provider).resource("ops", ctx ->
                ctx.tool(ctx.resourceTools().on("docs", new Tool.Spec("write", "Write", Map.of("ref","target")),
                        call -> true, action))).build();
        return Harness.builder().workspace(ws).stopOnToolFailure().model(r -> {
            assertEquals(1, r.turn(), "stale input must not be sent again");
            return new Decision.Use(new Tool.Call("c", "write", Map.of("ref", r.resources().targets().get(0).token())));
        });
    }

    private Resource item() { return new Resource(FIRST, new ResourceDescriptor("doc","a","")); }

    @Test void rechecksSendBeforeAnyReplan() {
        for (boolean revoked : List.of(true, false)) {
            var entered = new AtomicInteger();
            var harness = configure((access, ref) -> {
                if (access.purpose() == ResourceAccess.Purpose.SEND && entered.get() > 0) {
                    if (revoked) return Optional.empty();
                    throw new ResourceConflictException();
                }
                return Optional.of(item());
            }, call -> {
                entered.incrementAndGet();
                return Tool.Result.conflict("stale");
            }).build();
            try (var h = harness.openWorkspace("w","actor"); var s = h.openSession()) {
                var result = s.run(TASK);
                assertEquals(revoked ? DENIED : CONFLICT, result.status());
                assertEquals(Observation.Status.CONFLICT, result.observations().get(0).status());
                assertEquals(1, entered.get());
                assertTrue(result.citations().isEmpty());
            }
        }
    }

    @Test void twoSessionsPassPreflightAndOnlyOneConditionalWriteCommits() throws Exception {
        var version = new AtomicInteger(7);
        var ready = new CountDownLatch(2);
        var gate = new CyclicBarrier(3);
        var harness = configure((access, ref) -> Optional.of(item()), call -> {
            int expected = Integer.parseInt(call.ref().revision().orElseThrow());
            assertEquals(7, expected);
            assertEquals(expected, version.get());
            ready.countDown();
            try {
                gate.await(5, TimeUnit.SECONDS);
            } catch (Exception e) { throw new AssertionError(e); }
            return version.compareAndSet(expected, expected+1)
                    ? Tool.Result.complete(new Decision.Finish("committed").withValue(expected+1))
                    : Tool.Result.conflict("not applied");
        }).maxConflictReplans(0).build();
        var pool = Executors.newFixedThreadPool(2);
        try (var handle = harness.openWorkspace("w", "actor"); var a = handle.openSession(); var b = handle.openSession()) {
            var first = pool.submit(() -> a.run(TASK));
            var second = pool.submit(() -> b.run(TASK));
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, handle::close);
            gate.await(4, TimeUnit.SECONDS);
            var results = List.of(first.get(7, TimeUnit.SECONDS), second.get(7, TimeUnit.SECONDS));
            assertEquals(8, version.get());
            assertEquals(Set.of(CONFLICT, COMPLETED), Set.of(results.get(0).status(), results.get(1).status()));
            assertEquals(1, results.stream().filter(r -> r.value(Integer.class).isPresent()).count());
            assertTrue(results.stream().allMatch(r -> r.trace().size() == 1));
        } finally {
            pool.shutdownNow();
        }
    }
}
