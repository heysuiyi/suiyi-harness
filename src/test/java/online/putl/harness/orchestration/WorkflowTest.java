package online.putl.harness.orchestration;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowTest {
    final Workspace space = new Workspace("publish result", "validate before publishing", Map.of());
    final Role producer = new Role("producer", "publish result", Set.of("result"), Set.of("result"));
    final Role consumer = new Role("consumer", "read result", Set.of("result"), Set.of());

    AgentLoop agent(Role role, ModelClient client) {
        var assembler = new ContextAssembler(1024, b -> b.text().length(),
                List.of(ContextAssembler.artifact("result", 0, false)));
        return new AgentRuntime(space, assembler).agent(new AgentProfile(role, Set.of()),
                Environment.empty(), new ToolRegistry(List.of()), client);
    }

    Workflow pipeline(AgentLoop first, ModelClient consume) {
        return new Workflow(List.of(new Workflow.Stage("publish", first, "publish result", 2),
                new Workflow.Stage("consume", agent(consumer, consume), "read result", 2)));
    }

    AgentLoop publish(String value) {
        return agent(producer, r -> new Decision.Finish("private response", Map.of("result", value)))
                .requiring((r, proposal) -> !proposal.changes().getOrDefault("result", "").isBlank());
    }

    @Test void sharesOnlyPublishedArtifactsAndChecksBeforeCommit() {
        var result = pipeline(publish("v1"), r -> {
            assertTrue(r.observations().isEmpty());
            assertFalse(r.context().toString().contains("private response"));
            assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("result") && b.text().equals("v1")));
            return new Decision.Finish("received");
        }).run(2);
        assertEquals(COMPLETED, result.status());
        assertEquals(2, result.outcomes().size());
        assertEquals(1, space.snapshot().version());
    }

    @Test void stagePreviewsGoToTheHostAndDoNotBecomeInputsOrConsumeTurns() {
        var stages = new ArrayList<String>();
        var updates = new ArrayList<StreamDelta>();
        StreamingModelClient write = (r, send) -> {
            send.accept("private");
            send.accept("preview");
            assertEquals(2, updates.size());
            return new Decision.Finish("done", Map.of("result", "v1"));
        };
        StreamingModelClient read = (r, send) -> {
            assertFalse(r.context().toString().contains("private"));
            assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("v1")));
            assertTrue(r.observations().isEmpty());
            send.accept("reading");
            return new Decision.Finish("verified");
        };
        var result = pipeline(agent(producer, write), read).runStreaming(2, (name, delta) -> {
            stages.add(name);
            updates.add(delta);
        });
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of("publish", "publish", "consume"), stages);
        assertEquals(updates.get(0).runId(), updates.get(1).runId());
        assertNotEquals(updates.get(1).runId(), updates.get(2).runId());
        assertTrue(updates.stream().allMatch(delta -> delta.turn() == 1));
    }

    @Test void disconnectAndCancellationStopHandoffWhileEarlierCommitsRemain() {
        StreamingModelClient stream = (r, send) -> {
            send.accept("partial");
            return new Decision.Finish("done");
        };
        var interrupted = pipeline(agent(producer, stream), r -> fail())
                .runStreaming(2, (name, d) -> { throw new IllegalStateException("disconnected"); });
        assertEquals(RUNTIME_FAILED, interrupted.status());
        assertEquals("publish", interrupted.nextStage());
        assertEquals(1, interrupted.outcomes().size());
        var stop = new AtomicBoolean();
        var cancelled = pipeline(publish("v1"), stream).runStreaming(2, stop::get, (name, d) -> stop.set(true));
        assertEquals(CANCELLED, cancelled.status());
        assertEquals("consume", cancelled.nextStage());
        assertEquals("v1", space.snapshot().artifacts().get("result"));
    }

    @Test void stopsOnRejectionQuestionOrBudgetWithoutStartingConsumer() {
        assertEquals(REJECTED, pipeline(publish(""), r -> fail()).run(2).status());
        assertEquals(0, space.snapshot().version());
        var question = agent(producer, r -> new Decision.Ask("Which input?"));
        assertEquals(NEEDS_INPUT, pipeline(question, r -> fail()).run(2).status());
        var limited = pipeline(agent(producer, r -> new Decision.Finish("ok")), r -> fail()).run(1);
        assertEquals(TURN_LIMIT, limited.status());
        assertEquals("consume", limited.nextStage());
    }

    @Test void cancellationDuringAcceptancePreventsPublication() {
        var stop = new AtomicBoolean();
        var publisher = agent(producer, r -> new Decision.Finish("done", Map.of("result", "v1")))
                .requiring((r, proposal) -> { stop.set(true); return true; });
        assertEquals(CANCELLED, pipeline(publisher, r -> fail()).run(2, stop::get).status());
        assertEquals(0, space.snapshot().version());
    }
}
