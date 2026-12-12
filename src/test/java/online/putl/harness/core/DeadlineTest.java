package online.putl.harness.core;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.orchestration.Workflow;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class DeadlineTest {
    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 5);
    private final Deadline deadline = new Deadline(Duration.ofNanos(10), now::get);
    private final Workspace space = new Workspace("goal", "", Map.of());

    private AgentLoop loop(ModelClient model, Tool... tools) {
        var profile = new AgentProfile(new Role("processor", "process", Set.of("result"), Set.of("result")),
                Set.of("read"));
        return new AgentRuntime(space, new ContextAssembler(10, b -> 1, List.of()))
                .agent(profile, Environment.empty(), new ToolRegistry(List.of(tools)), model);
    }

    @Test void stagesShareTimeEvenAcrossClockWrapAndKeepEarlierCommits() {
        var first = loop(r -> {
            now.addAndGet(6);
            assertFalse(r.cancelled().getAsBoolean());
            return new Decision.Finish("first", Map.of("result", "v1"));
        });
        var second = loop(r -> {
            assertEquals(Duration.ofNanos(4), deadline.remaining());
            now.addAndGet(4);
            assertTrue(r.cancelled().getAsBoolean());
            return new Decision.Finish("late", Map.of("result", "v2"));
        });
        var workflow = new Workflow(List.of(new Workflow.Stage("first", first, "publish", 1),
                new Workflow.Stage("second", second, "update", 1)));
        var result = workflow.run(2, deadline);
        assertEquals(CANCELLED, result.status());
        assertEquals("second", result.nextStage());
        assertEquals(2, result.outcomes().size());
        assertEquals("v1", space.snapshot().artifacts().get("result"));
        assertEquals(Duration.ZERO, deadline.remaining());
    }

    @Test void expirationBetweenStagesDoesNotStartTheNextRun() {
        var first = loop(r -> new Decision.Finish("done")).observing(event -> {
            if (event instanceof RunEvent.Finished) now.addAndGet(11);
        });
        var workflow = new Workflow(List.of(new Workflow.Stage("first", first, "read", 1),
                new Workflow.Stage("second", loop(r -> fail()), "check", 1)));
        var result = workflow.run(2, deadline);
        assertEquals(CANCELLED, result.status());
        assertEquals(1, result.outcomes().size());
        assertEquals("second", result.nextStage());
        assertEquals(Duration.ZERO, deadline.remaining());
    }

    @Test void activeToolsCanObserveExpiryAndReturnedResultsArePreserved() {
        var tool = new Tool(new Tool.Spec("read", "inspect", Map.of()), i -> true, i -> {
            now.addAndGet(10);
            assertTrue(i.cancelled().getAsBoolean());
            return "late";
        });
        var result = loop(r -> new Decision.Use(new Tool.Call("id", "read", Map.of())), tool)
                .run("read", 2, deadline);
        assertEquals(CANCELLED, result.status());
        assertEquals("late", result.observations().get(0).text());
        assertEquals(1, result.trace().size());
    }

    @Test void zeroExpiresImmediatelyAndInvalidTimeoutsAreRejected() {
        assertEquals(CANCELLED, loop(r -> fail()).run("read", 1, Deadline.after(Duration.ZERO)).status());
        assertThrows(IllegalArgumentException.class, () -> Deadline.after(Duration.ofNanos(-1)));
        assertThrows(IllegalArgumentException.class, () -> Deadline.after(Duration.ofSeconds(Long.MAX_VALUE)));
    }
}
