package online.putl.harness.core;

import online.putl.harness.*;
import online.putl.harness.client.*;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

import static online.putl.harness.LoopFixture.*;
import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class StreamingModelTest {
    private final ArtifactStore space = new ArtifactStore(Map.of());
    private final LoopFixture runtime = new LoopFixture(space, blocks(20));
    private final Role role = new Role("processor", "check", Set.of("read"), Set.of("result"), Set.of("result"));
    private final AtomicInteger calls = new AtomicInteger();
    private final List<RunEvent> events = new ArrayList<>();
    private final List<StreamDelta> deltas = new ArrayList<>();
    private final Decision.Use use = useTool("id", "read");
    private final Decision.Finish finish = new Decision.Finish("accepted", Map.of("result", "verified"));

    private AgentLoop agent(DecisionSource client) {
        var read = Tool.of(spec("read", "read input"), i -> true, i -> {
            calls.incrementAndGet();
            return "value";
        });
        return runtime.loop(role, read, client).observing(events::add);
    }

    @Test void emitsDuringGenerationAndOnlyTheCompleteDecisionCanAct() {
        var retained = new AtomicReference<Consumer<String>>();
        StreamingDecisionSource client = (request, send) -> {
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
        var result = agent(client).requiring((r, f) -> f.equals(finish)).run("check", 2).onProgress(deltas::add).result();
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
        StreamingDecisionSource client = (r, send) -> {
            assertThrows(CancellationException.class, () -> send.accept("first"));
            stop.set(false);
            assertTrue(r.cancelled().getAsBoolean());
            assertThrows(CancellationException.class, () -> send.accept("more"));
            return use;
        };
        var result = agent(client).run("inspect", 2, stop::get).onProgress(d -> {
            deltas.add(d);
            stop.set(true);
        }).result();
        assertEquals(CANCELLED, result.status());
        assertEquals(1, deltas.size());
        assertEquals(0, calls.get());
        assertEquals(2, events.size());
        assertEquals(CANCELLED, assertInstanceOf(RunEvent.Finished.class, events.get(1)).status());
    }

    @Test void receiverCancellationDetailsStayPrivateEvenAcrossAnAdapterThread() {
        StreamingDecisionSource client = (r, send) -> {
            var stopped = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                    assertThrows(CancellationException.class, () -> send.accept("first"))).join();
            assertFalse(stopped.toString().contains("private"));
            assertNull(stopped.getCause());
            assertTrue(r.cancelled().getAsBoolean());
            return finish;
        };
        var call = agent(client).run("inspect", 1).onProgress(d -> { throw new CancellationException("private"); });
        var error = assertThrows(IllegalStateException.class, call::result);
        assertInstanceOf(CancellationException.class, error.getCause());
        assertFalse(error.toString().contains("private"));
        assertEquals(0, space.snapshot().version());
    }

    @Test void receiverFailureCannotBeSwallowedToCommitOrExposeItsMessage() {
        StreamingDecisionSource client = (r, send) -> {
            assertThrows(CancellationException.class, () -> send.accept("preview"));
            return finish;
        };
        var call = agent(client).run("inspect", 1).onProgress(d -> { throw new IllegalStateException("secret"); });
        var error = assertThrows(IllegalStateException.class, call::result);
        assertEquals("secret", error.getCause().getMessage());
        assertFalse(error.toString().contains("secret"));
        assertEquals(RUNTIME_FAILED, assertInstanceOf(RunEvent.Finished.class, events.get(1)).status());
        assertSame(error, assertThrows(IllegalStateException.class, call::result));
        assertEquals(0, space.snapshot().version());
    }

    @Test void aBrokenOrIncompleteStreamKeepsOnlyPriorExchanges() {
        for (boolean missingDecision : List.of(true, false)) {
            var retained = new AtomicReference<Consumer<String>>();
            StreamingDecisionSource client = (r, send) -> {
                if (r.turn() == 1) return use;
                retained.set(send);
                send.accept("unfinished");
                if (missingDecision) return null;
                throw new IllegalStateException("secret");
            };
            deltas.clear();
            events.clear();
            var result = agent(client).run("inspect", 3).onProgress(deltas::add).result();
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
        StreamingDecisionSource client = (r, send) -> { send.accept("preview"); return finish; };
        var loop = agent(client);
        var denied = loop.authorizingRequests(r -> false).run("check", 1).onProgress(deltas::add).result();
        var oversized = loop.withRequestBudget(5, 2, r -> 4).run("check", 1).onProgress(deltas::add).result();
        assertEquals(DENIED, denied.status());
        assertEquals(CONTEXT_LIMIT, oversized.status());
        assertTrue(denied.trace().isEmpty() && oversized.trace().isEmpty() && deltas.isEmpty());
        var rejected = loop.requiring((r, f) -> false).run("check", 1).onProgress(deltas::add).result();
        assertEquals(REJECTED, rejected.status());
        assertEquals(0, space.snapshot().version());
        var conflict = loop.run("check", 1).onProgress(d ->
                space.commit(0, role, Map.of("result", "other"))).result();
        assertEquals(CONFLICT, conflict.status());
        assertEquals("other", space.snapshot().artifacts().get("result"));
    }

    @Test void plainClientsDoNotReplayFinalTextAndStreamingClientsAlsoSupportOrdinaryRuns() {
        assertEquals(COMPLETED, agent(r -> finish).run("check", 1).onProgress(deltas::add).result().status());
        assertTrue(deltas.isEmpty());
        StreamingDecisionSource client = (r, send) -> { send.accept("preview"); return new Decision.Ask("clarify"); };
        var loop = agent(client);
        var ordinary = loop.run("check", 1).result();
        assertEquals(NEEDS_INPUT, ordinary.status());
        assertEquals(ordinary, loop.run("check", 1).onProgress(deltas::add).result());
        var second = new ArrayList<StreamDelta>();
        assertEquals(ordinary, loop.run("check", 1).onProgress(second::add).result());
        assertEquals(1, deltas.size());
        assertNotEquals(deltas.get(0).runId(), second.get(0).runId());
    }
}
