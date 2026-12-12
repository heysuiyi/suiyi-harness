package online.putl.harness.core;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.observability.RunEvent.ToolOutcome.*;
import static org.junit.jupiter.api.Assertions.*;

class RunEventTest {
    final List<RunEvent> events = new ArrayList<>();
    final Workspace space = new Workspace("private goal", "rules", Map.of());
    final AgentProfile profile = new AgentProfile(new Role("role", "update", Set.of("result"),
            Set.of("result")), Set.of("privateTool"));
    final Decision.Use use = new Decision.Use(new Tool.Call("private-id", "privateTool", Map.of("key", "private")));

    AgentLoop agent(Predicate<Tool.Invocation> authorize, Tool.Handler handler, ModelClient model) {
        var tool = new Tool(new Tool.Spec("privateTool", "Inspect", Map.of("key", "Target")), authorize, handler);
        return new AgentRuntime(space, new ContextAssembler(1024, b -> b.text().length(), List.of()))
                .agent(profile, Environment.empty(), new ToolRegistry(List.of(tool)), model);
    }

    RunEvent.ToolFinished attempt(RunResult result) {
        assertEquals(3, events.size());
        var start = assertInstanceOf(RunEvent.Started.class, events.get(0));
        var tool = assertInstanceOf(RunEvent.ToolFinished.class, events.get(1));
        var end = assertInstanceOf(RunEvent.Finished.class, events.get(2));
        assertEquals(start.runId(), tool.runId());
        assertEquals(start.runId(), end.runId());
        assertEquals(1, tool.turn());
        assertEquals(result.status(), end.status());
        assertEquals(result.trace().size(), end.modelCalls());
        assertFalse(events.toString().contains("private"));
        return tool;
    }

    @Test void cancellationBeforeAndInsideTheHandlerHaveDifferentRecoveryImplications() {
        var stop = new AtomicBoolean();
        var calls = new AtomicInteger();
        var loop = agent(i -> { stop.set(true); return true; }, i -> {
            calls.incrementAndGet();
            throw new CancellationException("private");
        }, r -> use).observing(events::add);

        var before = loop.run("private", 2, stop::get);
        assertEquals(CANCELLED, before.status());
        var skipped = attempt(before);
        assertEquals(NOT_STARTED, skipped.outcome());
        assertTrue(skipped.observationStatus().isEmpty());
        assertEquals(0, calls.get());

        events.clear();
        var during = loop.run("private", 2);
        assertEquals(CANCELLED, during.status());
        var uncertain = attempt(during);
        assertNotEquals(skipped.runId(), uncertain.runId());
        assertEquals(UNCERTAIN, uncertain.outcome());
        assertTrue(during.observations().isEmpty());
        assertEquals(1, calls.get());
    }

    @Test void workspaceChangeDuringAuthorizationStopsTheDispatchBeforeTheHandler() {
        var calls = new AtomicInteger();
        var result = agent(i -> {
            var writer = new AgentRuntime(space, new ContextAssembler(10, b -> 1, List.of()));
            writer.run(profile.role(), "update", ctx -> Map.of("result", "new"));
            return true;
        }, i -> Integer.toString(calls.incrementAndGet()), r -> use).observing(events::add).run("inspect", 2);

        assertEquals(CONFLICT, result.status());
        assertEquals(1, result.trace().size());
        assertTrue(result.observations().isEmpty());
        var skipped = attempt(result);
        assertEquals(NOT_STARTED, skipped.outcome());
        assertTrue(skipped.observationStatus().isEmpty());
        assertEquals(0, calls.get());
        assertEquals("new", space.snapshot().artifacts().get("result"));
    }

    @Test void toolFailureAloneDoesNotTellWhetherTheHandlerRan() {
        var rejected = agent(i -> { throw new IllegalStateException(); }, i -> fail(), r -> use)
                .observing(events::add).run("inspect", 1);
        var before = attempt(rejected);
        assertEquals(Optional.of(Observation.Status.FAILED), before.observationStatus());
        assertEquals(NOT_STARTED, before.outcome());

        events.clear();
        var failed = agent(i -> true, i -> { throw new IllegalStateException(); }, r -> use)
                .observing(events::add).run("inspect", 1);
        var after = attempt(failed);
        assertEquals(before.observationStatus(), after.observationStatus());
        assertEquals(UNCERTAIN, after.outcome());
    }

    @Test void cancellationAfterReturnKeepsTheObservedResult() {
        var stop = new AtomicBoolean();
        var result = agent(i -> true, i -> { stop.set(true); return "private output"; }, r -> use)
                .observing(events::add).run("inspect", 2, stop::get);
        assertEquals(CANCELLED, result.status());
        assertEquals("private output", result.observations().get(0).text());
        assertEquals(RETURNED, attempt(result).outcome());
        assertEquals(0, space.snapshot().version());
    }

    @Test void observerFailureCannotChangeAcceptanceOrReplayACompletedAction() {
        var loop = agent(i -> true, i -> "private output", r -> r.turn() == 1 ? use
                : new Decision.Finish("private response", Map.of("result", "published"))).observing(event -> {
            events.add(event);
            throw new IllegalStateException("diagnostic failure");
        });
        var rejected = loop.requiring((r, f) -> false).run("inspect", 2);
        assertEquals(REJECTED, rejected.status());
        assertEquals(RETURNED, attempt(rejected).outcome());
        assertEquals(0, space.snapshot().version());
        events.clear();
        var completed = loop.run("inspect", 2);
        assertEquals(COMPLETED, completed.status());
        assertEquals(Optional.of(Observation.Status.SUCCESS), attempt(completed).observationStatus());
        assertEquals(1, space.snapshot().version());
    }

    @Test void onlyDispatchedCallsProduceToolEvents() {
        var loop = agent(i -> false, i -> fail(), r -> use).observing(events::add);
        var repeated = loop.run("inspect", 2);
        assertEquals(DUPLICATE_CALL, repeated.status());
        var denied = attempt(repeated);
        assertEquals(NOT_STARTED, denied.outcome());
        assertEquals(Optional.of(Observation.Status.DENIED), denied.observationStatus());
        events.clear();
        loop.run("inspect", 1, () -> true);
        assertEquals(2, events.size());
        var end = assertInstanceOf(RunEvent.Finished.class, events.get(1));
        assertEquals(CANCELLED, end.status());
        assertEquals(0, end.modelCalls());
    }
}
