package online.putl.harness.core;

import online.putl.harness.*;
import online.putl.harness.client.*;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static online.putl.harness.LoopFixture.*;
import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.core.StreamDelta.Source.*;
import static org.junit.jupiter.api.Assertions.*;

class StreamingToolTest {
    private final List<StreamDelta> deltas = new ArrayList<>();
    private final List<RunEvent> events = new ArrayList<>();
    private final Decision.Use use = useTool("id", "read");

    private AgentLoop agent(boolean allowed, Tool.StreamingHandler handler, DecisionSource client) {
        var runtime = new LoopFixture(blocks(12));
        var role = new Role("reader", "inspect", Set.of("read"));
        var tool = Tool.of(spec("read", "check"), i -> allowed, handler);
        return runtime.loop(role, tool, client);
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
        StreamingDecisionSource client = (r, send) -> {
            send.accept("preview");
            if (r.turn() == 1) return use;
            retained.get().accept("late");
            assertEquals(1, r.observations().size());
            assertEquals("raw", r.observations().get(0).text());
            assertEquals(List.of(span), r.observations().get(0).evidence());
            assertFalse(r.context().toString().contains("progress"));
            return new Decision.Finish("done");
        };
        var result = agent(true, handler, client).run("inspect", 2).onProgress(deltas::add).result();
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(MODEL, TOOL, TOOL, MODEL), deltas.stream().map(StreamDelta::source).toList());
        assertEquals(List.of(1, 1, 1, 2), deltas.stream().map(StreamDelta::turn).toList());
        assertEquals(List.of("preview", "progress", "more", "preview"), deltas.stream().map(StreamDelta::text).toList());
        assertNotNull(deltas.get(0).runId());
        assertTrue(deltas.stream().allMatch(d -> d.runId().equals(deltas.get(0).runId())));
        assertFalse(result.toString().contains("progress"));
    }

    @Test void rejectsBeforeProgressAndDoesNotReplayNonStreamingResults() {
        var denied = agent(false, (i, p) -> fail(), r -> use).run("inspect", 1).onProgress(deltas::add).result();
        assertEquals(Observation.Status.DENIED, denied.observations().get(0).status());
        var loop = agent(true, (i, p) -> new Observation.Output("private"), r -> use);
        assertEquals(loop.run("check", 1).result(), loop.run("check", 1).onProgress(deltas::add).result());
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
            var call = loop.run("inspect", 2).onProgress(delta -> {
                if (cancel) throw new CancellationException();
                throw new IllegalStateException("private");
            });
            var failure = assertThrows(IllegalStateException.class, call::result);
            assertEquals(cancel, failure.getCause() instanceof CancellationException);
            assertEquals(3, events.size());
            var finished = assertInstanceOf(RunEvent.Finished.class, events.get(2));
            assertEquals(1, finished.modelCalls());
            assertEquals(RUNTIME_FAILED, finished.status());
            var tool = assertInstanceOf(RunEvent.ToolFinished.class, events.get(1));
            assertEquals(RunEvent.ToolOutcome.UNCERTAIN, tool.outcome());
            assertTrue(tool.observationStatus().isEmpty());
            assertFalse((events.toString() + failure).contains("private"));
        }
    }

    @Test void swallowingCancellationDoesNotAllowAnotherDecisionOrDiscardARealReturn() {
        var stop = new AtomicBoolean();
        var result = agent(true, (i, report) -> {
            assertThrows(CancellationException.class, () -> report.accept("progress"));
            stop.set(false);
            assertTrue(i.cancelled().getAsBoolean());
            return new Observation.Output("received");
        }, r -> use).observing(events::add).run("check", 2, stop::get).onProgress(delta -> stop.set(true)).result();
        assertEquals(CANCELLED, result.status());
        assertEquals(1, result.trace().size());
        assertEquals("received", result.observations().get(0).text());
        assertEquals(RunEvent.ToolOutcome.RETURNED,
                assertInstanceOf(RunEvent.ToolFinished.class, events.get(1)).outcome());
    }
}
