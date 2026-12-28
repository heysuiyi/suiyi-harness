package online.putl.harness.core;

import online.putl.harness.Communication;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Harness;
import online.putl.harness.HarnessRuntime;
import online.putl.harness.Role;
import online.putl.harness.client.Decision;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static online.putl.harness.core.RunResult.Status.CANCELLED;
import static org.junit.jupiter.api.Assertions.*;

class DeadlineTest {
    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 5);
    private final Deadline deadline = new Deadline(Duration.ofNanos(10), now::get);

    private Harness.Builder timed(Deadline limit) {
        return Harness.builder().workspace(c -> {
            c.communication(new Communication() {
                @Override public boolean cancelled() { return limit.getAsBoolean(); }
            });
            c.data(ContextAssembler.artifact("result", 1, false));
        });
    }

    @Test void stagesShareTimeEvenAcrossClockWrap() {
        var first = new Role("first", "publish", Set.of(), Set.of("result"), Set.of("result"));
        var second = new Role("second", "check", Set.of(), Set.of("result"), Set.of());
        var result = timed(deadline).maxTurns(2).runtime(HarnessRuntime.sequence(first, second)).model(r -> {
            if (r.context().roleId().equals("first")) {
                now.addAndGet(6);
                assertFalse(r.cancelled().getAsBoolean());
                return new Decision.Finish("first", Map.of("result", "v1"));
            }
            assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("v1")));
            assertEquals(Duration.ofNanos(4), deadline.remaining());
            now.addAndGet(4);
            assertTrue(r.cancelled().getAsBoolean());
            return new Decision.Finish("late");
        }).build().run("process");
        assertEquals(CANCELLED, result.status());
        assertEquals(Duration.ZERO, deadline.remaining());
    }

    @Test void activeToolsCanObserveExpiryAndReturnedResultsArePreserved() {
        var tool = new Tool(new Tool.Spec("read", "inspect", Map.of()), i -> true, i -> {
            now.addAndGet(10);
            assertTrue(i.cancelled().getAsBoolean());
            return "late";
        });
        var result = timed(deadline).tool(tool).model(r -> new Decision.Use(new Tool.Call("id", "read", Map.of())))
                .build().run("read");
        assertEquals(CANCELLED, result.status());
        assertEquals("late", result.observations().get(0).text());
        assertEquals(1, result.trace().size());
    }

    @Test @org.junit.jupiter.api.Timeout(10)
    void deadlineStopsQueuedWorkAndDrainsActiveSiblings() {
        var started = new CountDownLatch(1);
        var expired = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var tool = new Tool(new Tool.Spec("read", "inspect", Map.of()), i -> {
            assertNotEquals("queued", i.call().id());
            return true;
        }, i -> {
            switch (i.call().id()) {
                case "active" -> {
                    started.countDown();
                    assertTrue(expired.await(3, TimeUnit.SECONDS));
                    assertTrue(i.cancelled().getAsBoolean());
                    exited.countDown();
                    throw new java.util.concurrent.CancellationException();
                }
                case "returned" -> {
                    assertTrue(started.await(3, TimeUnit.SECONDS));
                    return "committed";
                }
                case "expire" -> {
                    now.addAndGet(10);
                    expired.countDown();
                    throw new java.util.concurrent.CancellationException();
                }
                default -> throw new AssertionError("queued tool started after deadline");
            }
        });
        var calls = java.util.stream.Stream.of("active", "returned", "expire", "queued")
                .map(id -> new Tool.Call(id, "read", Map.of())).toArray(Tool.Call[]::new);
        var result = timed(deadline).tool(tool, online.putl.harness.runtime.tool.ExecutionMode.PARALLEL)
                .maxCallsPerTurn(4).maxConcurrency(2).model(r -> Decision.batch(calls)).build().run("read");
        assertEquals(CANCELLED, result.status());
        assertEquals(0, exited.getCount());
        assertEquals(1, result.observations().size());
        assertEquals("committed", result.observations().get(0).text());
    }

    @Test void zeroExpiresImmediatelyAndInvalidTimeoutsAreRejected() {
        var result = timed(Deadline.after(Duration.ZERO)).model(r -> fail()).build().run("read");
        assertEquals(CANCELLED, result.status());
        assertThrows(IllegalArgumentException.class, () -> Deadline.after(Duration.ofNanos(-1)));
        assertThrows(IllegalArgumentException.class, () -> Deadline.after(Duration.ofSeconds(Long.MAX_VALUE)));
    }
}
