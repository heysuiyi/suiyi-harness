package online.putl.harness.core;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class StreamingModelTest {
    private final Workspace space = new Workspace("check", "rules", Map.of());
    private final AgentRuntime runtime = new AgentRuntime(space, new ContextAssembler(20, b -> 1, List.of()));
    private final Role role = new Role("processor", "check", Set.of("result"), Set.of("result"));
    private final AtomicInteger calls = new AtomicInteger();
    private final List<RunEvent> events = new ArrayList<>();
    private final List<StreamDelta> deltas = new ArrayList<>();
    private final Decision.Use use = new Decision.Use(new Tool.Call("id", "read", Map.of()));
    private final Decision.Finish finish = new Decision.Finish("accepted", Map.of("result", "verified"));

    private AgentLoop agent(ModelClient client) {
        var read = new Tool(new Tool.Spec("read", "read input", Map.of()), i -> true, i -> {
            calls.incrementAndGet();
            return "value";
        });
        return runtime.agent(new AgentProfile(role, Set.of("read")), Environment.empty(),
                new ToolRegistry(List.of(read)), client).observing(events::add);
    }

    @Test void emitsDuringGenerationAndOnlyTheCompleteDecisionCanAct() {
        var retained = new AtomicReference<Consumer<String>>();
        StreamingModelClient client = (request, send) -> {
            if (request.turn() == 1) {
                retained.set(send);
                send.accept("private preview");
                assertEquals("private preview", deltas.get(0).text());
                assertEquals(0, calls.get());
                return use;
            }
            retained.get().accept("too late");
            assertEquals(1, calls.get());
            assertEquals("value", request.observations().get(0).text());
            assertFalse(request.context().toString().contains("preview"));
            send.accept("a");
            send.accept("");
            send.accept(" \n");
            send.accept("🌍");
            assertEquals(4, deltas.size());
            assertEquals(0, space.snapshot().version());
            retained.set(send);
            return finish;
        };
        var result = agent(client).requiring((r, f) -> f.equals(finish)).runStreaming("check", 2, deltas::add);
        retained.get().accept("after run");
        assertEquals(COMPLETED, result.status());
        assertEquals("accepted", result.message());
        assertEquals("verified", space.snapshot().artifacts().get("result"));
        assertEquals(List.of("private preview", "a", " \n", "🌍"), deltas.stream().map(StreamDelta::text).toList());
        assertEquals(List.of(1, 2, 2, 2), deltas.stream().map(StreamDelta::turn).toList());
        assertTrue(deltas.stream().allMatch(d -> d.runId().equals(events.get(0).runId())
                && d.source() == StreamDelta.Source.MODEL));
        assertEquals(3, events.size());
        assertEquals(2, result.trace().size());
        assertFalse((events.toString() + result + deltas).contains("private preview"));
    }

    @Test void cancellationStopsProductionEvenIfTheAdapterCatchesTheException() {
        var stop = new AtomicBoolean();
        StreamingModelClient client = (r, send) -> {
            assertThrows(CancellationException.class, () -> send.accept("first"));
            stop.set(false);
            assertTrue(r.cancelled().getAsBoolean());
            assertThrows(CancellationException.class, () -> send.accept("more"));
            return use;
        };
        var result = agent(client).runStreaming("inspect", 2, stop::get, d -> {
            deltas.add(d);
            stop.set(true);
        });
        assertEquals(CANCELLED, result.status());
        assertEquals(1, deltas.size());
        assertEquals(0, calls.get());
        assertEquals(2, events.size());
        assertEquals(CANCELLED, assertInstanceOf(RunEvent.Finished.class, events.get(1)).status());
    }

    @Test void receiverCancellationDetailsStayPrivateEvenAcrossAnAdapterThread() {
        StreamingModelClient client = (r, send) -> {
            var stopped = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                    assertThrows(CancellationException.class, () -> send.accept("first"))).join();
            assertFalse(stopped.toString().contains("private"));
            assertNull(stopped.getCause());
            assertTrue(r.cancelled().getAsBoolean());
            return finish;
        };
        var result = agent(client).runStreaming("inspect", 1, d -> { throw new CancellationException("private"); });
        assertEquals(CANCELLED, result.status());
        assertEquals(0, space.snapshot().version());
    }

    @Test void receiverFailureCannotBeSwallowedToCommitOrExposeItsMessage() {
        StreamingModelClient client = (r, send) -> {
            assertThrows(CancellationException.class, () -> send.accept("preview"));
            return finish;
        };
        var result = agent(client).runStreaming("inspect", 1, d -> { throw new IllegalStateException("secret"); });
        assertEquals(RUNTIME_FAILED, result.status());
        assertFalse(result.message().contains("secret"));
        assertEquals(0, space.snapshot().version());
    }

    @Test void aBrokenOrIncompleteStreamKeepsOnlyPriorExchanges() {
        for (boolean missingDecision : List.of(true, false)) {
            var retained = new AtomicReference<Consumer<String>>();
            StreamingModelClient client = (r, send) -> {
                if (r.turn() == 1) return use;
                retained.set(send);
                send.accept("unfinished");
                if (missingDecision) return null;
                throw new IllegalStateException("secret");
            };
            deltas.clear();
            events.clear();
            var result = agent(client).runStreaming("inspect", 3, deltas::add);
            retained.get().accept("late");
            assertEquals(MODEL_FAILED, result.status());
            assertEquals(2, result.trace().size());
            assertEquals(1, result.observations().size());
            assertEquals(1, deltas.size());
            assertEquals(3, events.size());
            assertEquals(0, space.snapshot().version());
            assertFalse(result.toString().contains("secret"));
        }
    }

    @Test void previewsCannotBypassRequestChecksAcceptanceOrWorkspaceVersion() {
        StreamingModelClient client = (r, send) -> { send.accept("preview"); return finish; };
        var loop = agent(client);
        var denied = loop.authorizingRequests(r -> false).runStreaming("check", 1, deltas::add);
        var oversized = loop.withRequestBudget(5, 2, r -> 4).runStreaming("check", 1, deltas::add);
        assertEquals(DENIED, denied.status());
        assertEquals(CONTEXT_LIMIT, oversized.status());
        assertTrue(denied.trace().isEmpty() && oversized.trace().isEmpty() && deltas.isEmpty());
        var rejected = loop.requiring((r, f) -> false).runStreaming("check", 1, deltas::add);
        assertEquals(REJECTED, rejected.status());
        assertEquals(0, space.snapshot().version());
        var conflict = loop.runStreaming("check", 1, d ->
                runtime.run(role, "replace", c -> Map.of("result", "other")));
        assertEquals(CONFLICT, conflict.status());
        assertEquals("other", space.snapshot().artifacts().get("result"));
    }

    @Test void plainClientsDoNotReplayFinalTextAndStreamingClientsAlsoSupportOrdinaryRuns() {
        assertEquals(COMPLETED, agent(r -> finish).runStreaming("check", 1, deltas::add).status());
        assertTrue(deltas.isEmpty());
        StreamingModelClient client = (r, send) -> { send.accept("preview"); return new Decision.Ask("clarify"); };
        var loop = agent(client);
        var ordinary = loop.run("check", 1);
        assertEquals(NEEDS_INPUT, ordinary.status());
        assertEquals(ordinary, loop.runStreaming("check", 1, deltas::add));
        var second = new ArrayList<StreamDelta>();
        assertEquals(ordinary, loop.runStreaming("check", 1, second::add));
        assertEquals(1, deltas.size());
        assertNotEquals(deltas.get(0).runId(), second.get(0).runId());
    }
}
