package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static online.putl.harness.core.RunResult.Failure.Source.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class HostFailureTest {
    private static final Tool.Spec EDIT = new Tool.Spec("edit", "Edit", Map.of());
    private static final Decision.Use USE = new Decision.Use(new Tool.Call("1", EDIT.name(), Map.of()));

    @Test void preservesDispatchFailureOnlyForTheHost() {
        var error = new IllegalStateException("queue-timeout-123");
        var events = new ArrayList<RunEvent>();
        var result = Harness.builder().observe(events::add).model(r -> { throw error; }).build().run("write");
        assertEquals(MODEL_FAILED, result.status());
        var failure = result.failure().orElseThrow();
        assertEquals(MODEL, failure.source());
        assertSame(error, failure.cause().orElseThrow());
        assertFalse((events.toString() + result + failure).contains(error.getMessage()));
    }

    @Test void anExceptionCanStopBeforeTheNextRequestEvenOnTheLastTurn() {
        var error = new IllegalStateException("internal");
        for (boolean started : List.of(false, true)) {
            var tool = new Tool(EDIT, i -> {
                if (!started) throw error;
                return true;
            }, i -> { throw error; });
            var builder = Harness.builder().tool(tool).model(r -> {
                assertEquals(1, r.turn());
                return USE;
            }).stopOnToolFailure();
            for (int turns : List.of(1, 2)) {
                var events = new ArrayList<RunEvent>();
                var result = builder.observe(events::add).maxTurns(turns).build().run("edit");
                assertEquals(RUNTIME_FAILED, result.status());
                var failure = result.failure().orElseThrow();
                assertEquals(started ? TOOL_EXECUTION : TOOL_AUTHORIZATION, failure.source());
                assertSame(error, failure.cause().orElseThrow());
                var event = assertInstanceOf(RunEvent.ToolFinished.class, events.get(1));
                assertEquals(started ? RunEvent.ToolOutcome.UNCERTAIN : RunEvent.ToolOutcome.NOT_STARTED, event.outcome());
                assertEquals(Observation.Status.FAILED, result.observations().get(0).status());
                assertFalse((events.toString() + result).contains(error.getMessage()));
            }
        }
    }

    @Test void recoveryIsStillTheDefaultAndOnlyTheGenericFailureReachesTheModel() {
        var result = Harness.builder().tool(new Tool(EDIT, i -> true, i -> {
            throw new IllegalArgumentException("internal");
        })).model(r -> {
            if (r.turn() == 1) return USE;
            assertFalse(r.toString().contains("internal"));
            return new Decision.Finish("unavailable");
        }).build().run("edit");
        assertEquals(COMPLETED, result.status());
        assertEquals(TOOL_EXECUTION, result.failure().orElseThrow().source());
    }

    @Test void outputFailureTakesPriorityOverWrappedModelOrToolExceptions() {
        for (boolean tool : List.of(false, true)) {
            var events = new ArrayList<RunEvent>();
            var result = Harness.builder().stopOnToolFailure().observe(events::add)
                    .workspace(w -> w.communication(new Communication() {
                        @Override public void progress(Role actor, StreamDelta delta) {
                            throw new IllegalStateException("receiver-detail");
                        }
                    }))
                    .tool(Tool.responding(EDIT, i -> true, (i, progress) -> {
                        assertTrue(tool);
                        assertThrows(CancellationException.class, () -> progress.accept("update"));
                        throw new IllegalStateException("wrapped");
                    }))
                    .model((StreamingModelClient) (r, emit) -> {
                        assertEquals(1, r.turn());
                        if (tool) return USE;
                        assertThrows(CancellationException.class, () -> emit.accept("preview"));
                        throw new IllegalStateException("wrapped");
                    }).build().run("edit");
            assertEquals(RUNTIME_FAILED, result.status());
            var failure = result.failure().orElseThrow();
            assertEquals(OUTPUT, failure.source());
            assertTrue(failure.cause().isEmpty());
            assertFalse(result.toString().contains("receiver-detail"));
            if (tool) {
                var event = assertInstanceOf(RunEvent.ToolFinished.class, events.get(1));
                assertEquals(RunEvent.ToolOutcome.UNCERTAIN, event.outcome());
            } else {
                assertEquals(2, events.size());
            }
        }
    }
}
