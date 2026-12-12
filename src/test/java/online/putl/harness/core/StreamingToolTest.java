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
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.core.StreamDelta.Source.*;
import static org.junit.jupiter.api.Assertions.*;

class StreamingToolTest {
    private final List<StreamDelta> deltas = new ArrayList<>();
    private final List<RunEvent> events = new ArrayList<>();
    private final Decision.Use use = new Decision.Use(new Tool.Call("id", "read", Map.of()));

    private AgentLoop agent(boolean allowed, Tool.StreamingHandler handler, ModelClient client) {
        var runtime = new AgentRuntime(new Workspace("check", "", Map.of()),
                new ContextAssembler(12, b -> 1, List.of()));
        var role = new Role("reader", "inspect", Set.of(), Set.of());
        var tool = new Tool(new Tool.Spec("read", "check", Map.of()), i -> allowed, handler);
        return runtime.agent(new AgentProfile(role, Set.of("read")), Environment.empty(),
                new ToolRegistry(List.of(tool)), client);
    }

    @Test void onlyReturnedTextAndEvidenceReachTheNextRequest() {
        var retained = new AtomicReference<Consumer<String>>();
        var span = new TextEvidence("input", "v1", "text", 0, 3, 0);
        Tool.StreamingHandler handler = (i, report) -> {
            retained.set(report);
            report.accept("progress");
            assertEquals(TOOL, deltas.get(1).source());
            report.accept("more");
            return new Observation.Output("raw", List.of(span));
        };
        StreamingModelClient client = (r, send) -> {
            send.accept("preview");
            if (r.turn() == 1) return use;
            retained.get().accept("late");
            assertEquals(1, r.observations().size());
            assertEquals("raw", r.observations().get(0).text());
            assertEquals(List.of(span), r.observations().get(0).evidence());
            assertFalse(r.context().toString().contains("progress"));
            return new Decision.Finish("done");
        };
        var result = agent(true, handler, client).runStreaming("inspect", 2, deltas::add);
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(MODEL, TOOL, TOOL, MODEL), deltas.stream().map(StreamDelta::source).toList());
        assertEquals(List.of(1, 1, 1, 2), deltas.stream().map(StreamDelta::turn).toList());
        assertEquals(List.of("preview", "progress", "more", "preview"), deltas.stream().map(StreamDelta::text).toList());
        assertNotNull(deltas.get(0).runId());
        assertTrue(deltas.stream().allMatch(d -> d.runId().equals(deltas.get(0).runId())));
        assertFalse(result.toString().contains("progress"));
    }

    @Test void rejectsBeforeProgressAndDoesNotReplayNonStreamingResults() {
        var denied = agent(false, (i, p) -> fail(), r -> use).runStreaming("inspect", 1, deltas::add);
        assertEquals(Observation.Status.DENIED, denied.observations().get(0).status());
        var loop = agent(true, (i, p) -> new Observation.Output("private"), r -> use);
        assertEquals(loop.run("check", 1), loop.runStreaming("check", 1, deltas::add));
        assertTrue(deltas.isEmpty());
        var attempt = new Tool.Attempt(text -> fail());
        assertThrows(IllegalStateException.class, () -> attempt.report("too early"));
    }

    @Test void deliveryFailureAfterToolStartStopsTheRunAndDoesNotClaimSuccess() {
        var loop = agent(true, (i, report) -> {
            report.accept("private");
            return fail("Receiver stopped");
        }, r -> use).observing(events::add);
        for (boolean cancel : List.of(true, false)) {
            events.clear();
            var result = loop.runStreaming("inspect", 2, delta -> {
                if (cancel) throw new CancellationException();
                throw new IllegalStateException("private");
            });
            assertEquals(cancel ? CANCELLED : RUNTIME_FAILED, result.status());
            assertEquals(1, result.trace().size());
            assertTrue(result.observations().isEmpty());
            assertEquals(3, events.size());
            var tool = assertInstanceOf(RunEvent.ToolFinished.class, events.get(1));
            assertEquals(RunEvent.ToolOutcome.UNCERTAIN, tool.outcome());
            assertTrue(tool.observationStatus().isEmpty());
            assertFalse((events.toString() + result).contains("private"));
        }
    }

    @Test void swallowingCancellationDoesNotAllowAnotherDecisionOrDiscardARealReturn() {
        var stop = new AtomicBoolean();
        var result = agent(true, (i, report) -> {
            assertThrows(CancellationException.class, () -> report.accept("progress"));
            stop.set(false);
            assertTrue(i.cancelled().getAsBoolean());
            return new Observation.Output("received");
        }, r -> use).observing(events::add).runStreaming("check", 2, stop::get, delta -> stop.set(true));
        assertEquals(CANCELLED, result.status());
        assertEquals(1, result.trace().size());
        assertEquals("received", result.observations().get(0).text());
        assertEquals(RunEvent.ToolOutcome.RETURNED,
                assertInstanceOf(RunEvent.ToolFinished.class, events.get(1)).outcome());
    }
}
