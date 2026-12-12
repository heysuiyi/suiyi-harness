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
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class RequestBudgetTest {
    private final Workspace space = new Workspace("check", "rules", Map.of());
    private final Role role = new Role("processor", "inspect", Set.of("result"), Set.of("result"));

    private AgentLoop loop(int blocks, ModelClient client) {
        var read = new Tool(new Tool.Spec("read", "read", Map.of()), i -> true, i -> "private output");
        return new AgentRuntime(space, new ContextAssembler(blocks, b -> 1, List.of()))
                .agent(new AgentProfile(role, Set.of("read")), Environment.empty(), new ToolRegistry(List.of(read)), client);
    }

    @Test void countsProtocolInputsOnceAndKeepsOnlyPreviouslyAttemptedRequests() {
        var estimates = new AtomicInteger();
        var events = new ArrayList<RunEvent>();
        var result = loop(20, request -> {
            assertEquals(1, request.turn());
            return new Decision.Use(new Tool.Call("id", "read", Map.of()));
        }).withRequestBudget(10, 3, request -> {
            estimates.incrementAndGet();
            // One unit for the envelope. Use the native projections exactly once.
            return 1L + request.messages().size() + request.tools().size() + request.observations().size();
        }).observing(events::add).requiring((r, f) -> true).stoppingOnRepetition(2, Set.of("read")).run("check", 3);
        assertEquals(CONTEXT_LIMIT, result.status());
        assertEquals(2, estimates.get());
        assertEquals("private output", result.observations().get(0).text());
        assertEquals(1, result.trace().size());
        assertEquals(6, result.trace().get(0).cost());
        assertEquals(1, assertInstanceOf(RunEvent.Finished.class, events.get(2)).modelCalls());
    }

    @Test void rejectsBeforeTracingAndDoesNotOverflowWhenReservingOutput() {
        var events = new ArrayList<RunEvent>();
        var agent = loop(20, r -> fail()).observing(events::add);
        var result = agent.withRequestBudget(Long.MAX_VALUE, 1, r -> Long.MAX_VALUE)
                .withRequestBudget(10, 0, r -> fail()).run("inspect", 1);
        assertEquals(CONTEXT_LIMIT, result.status());
        assertTrue(result.trace().isEmpty());
        assertEquals(0, assertInstanceOf(RunEvent.Finished.class, events.get(1)).modelCalls());
        assertEquals(RUNTIME_FAILED, agent.withRequestBudget(10, 0, r -> -1).run("inspect", 1).status());
        assertThrows(IllegalArgumentException.class, () -> agent.withRequestBudget(0, 0, r -> 0));
        assertThrows(IllegalArgumentException.class, () -> agent.withRequestBudget(10, -1, r -> 0));
        assertThrows(IllegalArgumentException.class, () -> agent.withRequestBudget(10, 11, r -> 0));
    }

    @Test void fixedBlockOverflowAndDeniedRequestsBypassEstimation() {
        assertEquals(CONTEXT_LIMIT, loop(5, r -> fail()).withRequestBudget(10, 0, r -> fail())
                .run("inspect", 1).status());
        assertEquals(DENIED, loop(20, r -> fail()).withRequestBudget(10, 0, r -> fail())
                .authorizingRequests(r -> false).run("inspect", 1).status());
    }

    @Test void rechecksCancellationAndVersionAfterEstimation() {
        var stop = new AtomicBoolean();
        var agent = loop(20, r -> fail());
        var cancelled = agent.withRequestBudget(10, 0, r -> {
            stop.set(true);
            return 1;
        }).run("inspect", 1, stop::get);
        assertEquals(CANCELLED, cancelled.status());
        assertTrue(cancelled.trace().isEmpty());
        var conflict = agent.withRequestBudget(10, 0, r -> {
            new AgentRuntime(space, new ContextAssembler(5, b -> 1, List.of()))
                    .run(role, "update", c -> Map.of("result", "v2"));
            return 1;
        }).run("inspect", 1);
        assertEquals(CONFLICT, conflict.status());
        assertTrue(conflict.trace().isEmpty());
    }
}
