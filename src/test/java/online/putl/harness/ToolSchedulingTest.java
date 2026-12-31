package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(12)
class ToolSchedulingTest {
    private final Tool.Spec spec = new Tool.Spec("read", "Read", Map.of());
    private final Thread owner = Thread.currentThread();

    private static Tool.Call read(int index) { return new Tool.Call("" + index, "read", Map.of()); }

    @Test void parallelGroupsSlideWithinCapacityAndWaitAtSerialBarriers() {
        var two = new CyclicBarrier(2);
        var thirdStarted = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var finished = new AtomicInteger();
        var serial = new AtomicBoolean();
        var parallel = new Tool(spec, i -> {
            assertSame(owner, Thread.currentThread());
            return true;
        }, i -> {
            int index = Integer.parseInt(i.call().id());
            assertNotSame(owner, Thread.currentThread());
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                if (index < 2) two.await(4, TimeUnit.SECONDS);
                if (index == 0) assertTrue(thirdStarted.await(4, TimeUnit.SECONDS));
                if (index == 2) thirdStarted.countDown();
                if (index > 3) {
                    assertTrue(serial.get());
                    two.await(4, TimeUnit.SECONDS);
                }
            } finally {
                active.decrementAndGet();
                finished.incrementAndGet();
            }
            return i.call().id();
        });
        var barrier = new Tool(new Tool.Spec("barrier", "Wait", Map.of()), i -> true, i -> {
            assertSame(owner, Thread.currentThread());
            assertEquals(0, active.get());
            assertEquals(3, finished.get());
            serial.set(true);
            return "3";
        });
        var ws = Workspace.builder().tool(parallel, PARALLEL).tool(barrier, SERIAL).build();
        var result = Harness.builder().workspace(ws).maxCallsPerTurn(6).maxConcurrency(2).model(r ->
                r.turn() == 1 ? Decision.batch(read(0), read(1), read(2),
                        new Tool.Call("3", "barrier", Map.of()), read(4), read(5))
                        : new Decision.Finish("done")).build().run("read");
        assertEquals(COMPLETED, result.status());
        assertEquals(2, result.trace().size());
        assertEquals(2, peak.get());
        assertEquals(List.of("0","1","2","3","4","5"), result.observations().stream().map(Observation::text).toList());
        assertThrows(IllegalArgumentException.class, () -> Harness.builder().maxConcurrency(0));
    }

    @Test void isolatedParallelCallsStayOnTheOwnerAcrossBarriers() {
        var read = new Tool(spec, i -> true, i -> Thread.currentThread() == owner ? "owner" : "worker");
        var wait = new Tool(new Tool.Spec("wait", "Wait", Map.of()), i -> true, i -> "wait");
        var result = Harness.builder().tool(read, PARALLEL).tool(wait, SERIAL).maxCallsPerTurn(3).maxConcurrency(3)
                .model(r -> r.turn() == 1 ? Decision.batch(read(0), new Tool.Call("1", "wait", Map.of()), read(2))
                        : new Decision.Finish("done")).build().run("read");
        assertEquals(List.of("owner", "wait", "owner"), result.observations().stream().map(Observation::text).toList());
    }

    @Test void progressMayArriveOutOfOrderButFeedbackAndDiagnosticsFollowInput() {
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var progress = new ArrayList<Integer>();
        var events = new ArrayList<Integer>();
        var ws = Workspace.builder().communication(c -> new Communication() {
            public void progress(Role r, StreamDelta d) { progress.add(d.index().orElseThrow()); }
        }).build();
        var tool = new Tool(spec, i -> true, (Tool.StreamingHandler) (i, out) -> {
            String id = i.call().id();
            if (id.equals("0")) assertTrue(first.await(4, TimeUnit.SECONDS));
            if (id.equals("1")) assertTrue(second.await(4, TimeUnit.SECONDS));
            out.accept("progress");
            if (id.equals("2")) first.countDown();
            if (id.equals("0")) second.countDown();
            return new Observation.Output(id);
        });
        var result = Harness.builder().workspace(ws).tool(tool, PARALLEL).maxConcurrency(3).maxCallsPerTurn(3)
                .observe(e -> { if (e instanceof RunEvent.ToolFinished t) events.add(t.index()); })
                .model(r -> {
                    if (r.turn() == 1) return Decision.batch(read(0), read(1), read(2));
                    assertEquals(List.of("0", "1", "2"), r.observations().stream().map(Observation::text).toList());
                    return new Decision.Finish("ok");
                }).build().run("test");
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(2, 0, 1), progress);
        assertEquals(List.of(0, 1, 2), events);
    }

    @Test void queuedTargetLosesItsGrantBeforeStarting() {
        var two = new CyclicBarrier(2);
        var granted = new AtomicBoolean(true);
        var entered = new AtomicInteger();
        var ws = Workspace.builder().resource("guard", ctx -> ctx.guard(i -> {
            assertSame(owner, Thread.currentThread());
            return granted.get();
        })).build();
        var tool = new Tool(spec, i -> true, i -> {
            entered.incrementAndGet();
            two.await(4, TimeUnit.SECONDS);
            granted.set(false);
            return "ok";
        });
        var result = Harness.builder().workspace(ws).tool(tool, PARALLEL).maxCallsPerTurn(3).maxConcurrency(2)
                .model(r -> r.turn() == 1 ? Decision.batch(read(0), read(1), read(2))
                        : new Decision.Finish("ok")).build().run("test");
        assertEquals(COMPLETED, result.status());
        assertEquals(2, entered.get());
        assertEquals(Observation.Status.DENIED, result.observations().get(2).status());
    }

    @Test void nonExclusiveHandlersCannotPauseOrComplete() {
        for (var bad : List.of(Tool.Result.pause("private"), Tool.Result.complete(new Decision.Finish("no")))) {
            var agent = Harness.builder().tool(Tool.responding(spec, i -> true, (i,out) -> bad), PARALLEL)
                    .maxConcurrency(2).maxCallsPerTurn(2).model(r -> Decision.batch(read(0), read(1))).build();
            var result = agent.run("test");
            assertEquals(RUNTIME_FAILED, result.status());
            assertTrue(result.pauseReference().isEmpty());
            assertTrue(result.committedVersion().isEmpty());
        }
    }
}
