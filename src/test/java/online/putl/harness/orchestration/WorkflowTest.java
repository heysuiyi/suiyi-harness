package online.putl.harness.orchestration;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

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
