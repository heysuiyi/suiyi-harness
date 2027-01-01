package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

import static online.putl.harness.ToolFixture.thenFinish;
import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.observability.RunEvent.ToolOutcome.*;
import static online.putl.harness.runtime.tool.ExecutionMode.PARALLEL;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(12)
class BatchCancellationTest {
    private enum Stop { CANCEL, FAIL, OUTPUT, REVOKE }
    private static final Tool.Spec SPEC = new Tool.Spec("work", "Work", Map.of());

    private void check(Stop reason) {
        var cancel = new AtomicBoolean();
        var exited = new AtomicBoolean();
        var closed = new AtomicBoolean();
        var progress = new AtomicReference<Consumer<String>>();
        var updates = new AtomicInteger();
        var events = new ArrayList<RunEvent.ToolFinished>();
        var busy = new CountDownLatch(1);
        var primary = new IllegalArgumentException("private failure");
        var work = Tool.of(SPEC, i -> {
            if ("3".equals(i.call().id())) fail("queued work was authorized after stop");
            return true;
        }, (Tool.StreamingHandler) (i, out) -> {
            switch (i.call().id()) {
                case "0" -> {
                    busy.countDown();
                    try {
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (!i.cancelled().getAsBoolean() && System.nanoTime() < deadline) {
                            java.util.concurrent.locks.LockSupport.parkNanos(100_000);
                        }
                        assertTrue(i.cancelled().getAsBoolean());
                        assertFalse(closed.get());
                        throw new CancellationException("sibling stopped");
                    } finally { exited.set(true); }
                }
                case "1" -> {
                    assertTrue(busy.await(4, TimeUnit.SECONDS));
                    return new Observation.Output("committed");
                }
                case "2" -> {
                    progress.set(out);
                    if (reason == Stop.FAIL) throw primary;
                    if (reason == Stop.OUTPUT) out.accept("private progress");
                    if (reason == Stop.CANCEL) cancel.set(true);
                    throw new CancellationException();
                }
                default -> throw new AssertionError("queued operation started");
            }
        });
        var ws = Workspace.builder().resource("work", ctx -> {
            ctx.tool(work, PARALLEL);
            ctx.guard(i -> {
                if (reason == Stop.REVOKE && i.call().id().equals("2")) {
                    throw new ConcurrentModificationException();
                }
                return true;
            });
            ctx.communication(new Communication() {
                @Override public boolean cancelled() { return cancel.get(); }
                @Override public void progress(Role actor, StreamDelta delta) {
                    updates.incrementAndGet();
                    throw new IllegalStateException("disconnected");
                }
            });
            ctx.own(() -> closed.set(true));
        }).build();
        var result = Harness.builder().workspace(ws).maxCallsPerTurn(4).maxConcurrency(2).stopOnToolFailure()
                .observe(e -> { if (e instanceof RunEvent.ToolFinished f) events.add(f); })
                .decisions(r -> Decision.batch(call(0), call(1), call(2), call(3))).build().run("test").result();
        assertTrue(closed.get());
        assertTrue(exited.get());
        assertEquals(switch (reason) {
            case CANCEL -> CANCELLED;
            case REVOKE -> CONFLICT;
            default -> RUNTIME_FAILED;
        }, result.status());
        assertEquals(1, result.trace().size());
        assertEquals(List.of(UNCERTAIN, RETURNED, reason == Stop.REVOKE ? NOT_STARTED : UNCERTAIN, NOT_STARTED),
                events.stream().map(RunEvent.ToolFinished::outcome).toList());
        assertEquals("committed", result.observations().get(0).text());
        assertEquals(reason == Stop.FAIL ? 2 : 1, result.observations().size());
        if (reason == Stop.FAIL) assertSame(primary, result.failure().orElseThrow().cause().orElseThrow());
        if (reason == Stop.OUTPUT) assertEquals(RunResult.Failure.Source.OUTPUT, result.failure().orElseThrow().source());
        if (progress.get() != null) progress.get().accept("late");
        assertEquals(reason == Stop.OUTPUT ? 1 : 0, updates.get());
    }

    private static Tool.Call call(int i) { return new Tool.Call("" + i, "work", Map.of()); }

    @Test void knownAuthorizationFailureStopsBeforeTheNextAdmission() {
        var authorized = new ArrayList<String>();
        var problem = new IllegalStateException("permission service down");
        var work = Tool.of(SPEC, i -> {
            authorized.add(i.call().id());
            throw problem;
        }, i -> fail("not authorized"));
        var result = Harness.builder().tool(work, PARALLEL).maxCallsPerTurn(2).maxConcurrency(2)
                .stopOnToolFailure().decisions(r -> Decision.batch(call(0), call(1))).build().run("test").result();
        assertEquals(RUNTIME_FAILED, result.status());
        assertEquals(List.of("0"), authorized);
        assertEquals(1, result.observations().size());
        assertEquals(RunResult.Failure.Source.TOOL_AUTHORIZATION, result.failure().orElseThrow().source());
        assertSame(problem, result.failure().orElseThrow().cause().orElseThrow());
    }

    @Test void retainedInvocationsSeeClosedSignalsAfterSuccessfulRun() {
        var retained = new CopyOnWriteArrayList<Tool.Invocation>();
        var work = Tool.of(SPEC, i -> true, i -> {
            retained.add(i);
            assertFalse(i.cancelled().getAsBoolean());
            return "ok";
        });
        var result = Harness.builder().tool(work, PARALLEL).maxConcurrency(2).maxCallsPerTurn(2)
                .decisions(thenFinish(Decision.batch(call(0), call(1)), "ok"))
                .build().run("test").result();
        assertEquals(COMPLETED, result.status());
        assertEquals(2, retained.size());
        retained.forEach(i -> assertTrue(i.cancelled().getAsBoolean()));
    }

    @Test void cancellationDrainsStartedHandlersBeforeReleasingTheSession() { check(Stop.CANCEL); }

    @Test void outputFailureTakesPriorityOverALateReadListenerError() {
        var reading = new CountDownLatch(1);
        var receiverFailed = new CountDownLatch(1);
        var listener = new AtomicBoolean();
        var ws = Workspace.builder().resource("events", ctx -> {
            ctx.communication(new Communication() {
                @Override public void progress(Role actor, StreamDelta delta) {
                    receiverFailed.countDown();
                    throw new IllegalStateException("disconnected");
                }
            });
            ctx.on(TextEvidence.class, (role, read) -> {
                listener.set(true);
                throw new IllegalStateException("listener failed");
            });
        }).build();
        var work = Tool.of(SPEC, i -> true, (Tool.StreamingHandler) (i, emit) -> {
            if (i.call().id().equals("0")) {
                reading.countDown();
                assertTrue(receiverFailed.await(3, TimeUnit.SECONDS));
                return new Observation.Output("body", List.of(new TextEvidence("doc", "1", "text", 0, 4, 0)));
            }
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            emit.accept("progress");
            return fail();
        });
        var result = Harness.builder().workspace(ws).tool(work, PARALLEL).maxConcurrency(2).maxCallsPerTurn(2)
                .decisions(r -> Decision.batch(call(0), call(1))).build().run("test").result();
        assertTrue(listener.get());
        assertEquals(RUNTIME_FAILED, result.status());
        assertEquals("body", result.observations().get(0).text());
        assertEquals(RunResult.Failure.Source.OUTPUT, result.failure().orElseThrow().source());
    }
    @Test void outputFailureIsPreserved() { check(Stop.OUTPUT); }
    @Test void fastFailurePreservesCauseInsteadOfSiblingCancellation() { check(Stop.FAIL); }
    @Test void conflictAtAdmissionDoesNotStartQueuedHandlers() { check(Stop.REVOKE); }
}
