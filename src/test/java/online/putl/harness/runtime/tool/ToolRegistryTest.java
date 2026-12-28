package online.putl.harness.runtime.tool;

import online.putl.harness.Role;
import online.putl.harness.runtime.observation.Observation.Status;
import online.putl.harness.runtime.observation.Observation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class ToolRegistryTest {
    final Role reader = new Role("reader", "Read", Set.of("read"));
    final Tool.Spec spec = new Tool.Spec("read", "Read an item", Map.of("key", "Item ID"));
    final Tool.Call call = new Tool.Call("1", "read", Map.of("key", "public"));

    @Test void bindingDoesNotStartAHandlerAndCannotBeReplayed() {
        var checks = new AtomicInteger();
        var entered = new AtomicInteger();
        var tool = new Tool(spec, i -> checks.incrementAndGet() == 1, i -> "" + entered.incrementAndGet());
        var registry = new ToolRegistry(List.of(tool));
        var prepared = registry.prepare(reader, 1, 0, call, () -> false, new Tool.Attempt(),
                ignored -> {}, t -> t);
        assertEquals(1, checks.get());
        assertEquals(0, entered.get());
        assertTrue(prepared.authorized());
        var work = prepared.work();
        assertEquals(Status.SUCCESS, work.get().status());
        assertEquals(Status.FAILED, work.get().status());
        assertEquals(1, entered.get());
    }

    @Test void directDispatchMustNotSilentlyLoseAPauseReference() {
        var calls = new AtomicInteger();
        var registry = new ToolRegistry(List.of(Tool.responding(spec, i -> true, (i, progress) -> {
            calls.incrementAndGet();
            return Tool.Result.pause("opaque");
        })));
        assertThrows(IllegalArgumentException.class, () -> registry.invoke(reader, 1, 0, call, () -> false));
        var attempt = new Tool.Attempt();
        var observation = registry.invoke(reader, 1, 0, call, () -> false, attempt);
        assertEquals(1, calls.get());
        assertEquals(Status.SUCCESS, observation.status());
        assertEquals("opaque", attempt.takeResult().orElseThrow().pauseReference().orElseThrow());
        assertTrue(attempt.takeResult().isEmpty());
    }

    @Test void checksVisibilityArgumentShapeAndResourcePolicyBeforeExecuting() {
        var runs = new AtomicInteger();
        Tool read = new Tool(spec, i -> "public".equals(i.call().arguments().get("key")),
                i -> Integer.toString(runs.incrementAndGet()));
        Tool write = new Tool(new Tool.Spec("write", "Write", Map.of()), i -> true, i -> fail());
        var tools = new ToolRegistry(List.of(write, read));
        assertEquals(List.of(spec), tools.visible(reader));
        for (String name : List.of("write", "absent")) {
            var forged = new Tool.Call("2", name, Map.of());
            assertEquals(Status.DENIED, tools.invoke(reader, 1, 0, forged, () -> false).status());
        }
        var privateRead = new Tool.Call("3", "read", Map.of("key", "private"));
        assertEquals(Status.DENIED, tools.invoke(reader, 1, 0, privateRead, () -> false).status());
        assertEquals(Status.INVALID_ARGUMENTS, tools.invoke(reader, 1, 0,
                new Tool.Call("4", "read", Map.of()), () -> false).status());
        assertEquals(0, runs.get());
        assertEquals("1", tools.invoke(reader, 2, 3, call, () -> false).text());
        assertThrows(IllegalStateException.class, () -> new ToolRegistry(List.of(read, read)));
    }

    @Test void progressEndsWithTheDispatchEvenForDirectRegistryCalls() {
        var retained = new AtomicReference<Consumer<String>>();
        var updates = new AtomicInteger();
        Tool.StreamingHandler handler = (i, progress) -> {
            retained.set(progress);
            progress.accept("first");
            return new Observation.Output("done");
        };
        var tools = new ToolRegistry(List.of(new Tool(spec, i -> true, handler)));
        var attempt = new Tool.Attempt(d -> updates.incrementAndGet());
        var observation = tools.invoke(reader, 1, 0, call, () -> false, attempt);
        assertEquals(Status.SUCCESS, observation.status());
        retained.get().accept("late");
        assertEquals(1, updates.get());
        assertTrue(attempt.started());
        var broken = new Tool.Attempt(d -> { throw new IllegalStateException("private"); });
        var stop = assertThrows(CancellationException.class, () -> tools.invoke(reader, 2, 0, call, () -> false, broken));
        assertFalse(stop.toString().contains("private"));
        assertNull(stop.getCause());
    }

    @Test void checksCancellationAgainAfterAuthorization() {
        var stop = new AtomicBoolean();
        var tools = new ToolRegistry(List.of(new Tool(spec, i -> { stop.set(true); return true; }, i -> fail())));
        assertThrows(CancellationException.class, () -> tools.invoke(reader, 1, 0, call, stop::get));
    }

    @Test void cancellationDuringTheTargetCheckSkipsTheApprovalPrompt() {
        var stop = new AtomicBoolean();
        var tool = new Tool(spec, i -> fail("Prompt after cancellation"), i -> fail());
        var registry = new ToolRegistry(List.of(tool)).forTurn(Map.of(), i -> {
            stop.set(true);
            return true;
        });
        assertThrows(CancellationException.class, () -> registry.invoke(reader, 1, 0, call, stop::get));
    }

    @Test void revokingAvailabilityDuringApprovalNeverStartsTheHandler() {
        var enabled = new AtomicBoolean(true);
        var approvals = new AtomicInteger();
        var tool = new Tool(spec, invocation -> {
            approvals.incrementAndGet();
            enabled.set(false);
            return true;
        }, invocation -> fail("Disabled while waiting for approval"));
        var tools = new ToolRegistry(List.of(tool)).forTurn(Map.of(), i -> enabled.get());
        var attempt = new Tool.Attempt();
        assertEquals(Status.DENIED, tools.invoke(reader, 1, 0, call, () -> false, attempt).status());
        assertEquals(1, approvals.get());
        assertFalse(attempt.started());
    }

    @Test void exceptionDetailsStayOutOfObservation() {
        var tools = new ToolRegistry(List.of(new Tool(spec, i -> true, i -> {
            throw new IllegalStateException("private-token");
        })));
        var observation = tools.invoke(reader, 1, 0, call, () -> false);
        assertEquals(Status.FAILED, observation.status());
        assertFalse(observation.describe().contains("private-token"));
    }

    @Test void resourceAvailabilityCanNarrowButNeverExpandRoleGrants() {
        var available = new AtomicBoolean(true);
        Tool read = new Tool(spec, i -> true, i -> fail());
        Tool write = new Tool(new Tool.Spec("write", "write", Map.of()), i -> true, i -> fail());
        var tools = new ToolRegistry(List.of(read, write)).forTurn(Map.of(), i -> available.get());
        assertEquals(List.of(spec), tools.visible(reader));
        assertEquals(Status.DENIED, tools.invoke(reader, 1, 0, new Tool.Call("2", "write", Map.of()), () -> false).status());
        available.set(false);
        assertEquals(Status.DENIED, tools.invoke(reader, 1, 0, call, () -> false).status());
    }
}
