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
    final Workspace space = new Workspace("prepare brief", "cite sources", Map.of());
    final Role writer = new Role("writer", "draft", Set.of("draft"), Set.of("draft"));
    final Role reviewer = new Role("reviewer", "review", Set.of("draft"), Set.of());

    AgentLoop agent(Role role, ModelClient client) {
        var assembler = new ContextAssembler(1024, b -> b.text().length(),
                List.of(ContextAssembler.artifact("draft", 0, false)));
        return new AgentRuntime(space, assembler).agent(new AgentProfile(role, Set.of()),
                Environment.empty(), new ToolRegistry(List.of()), client);
    }

    Workflow pipeline(AgentLoop first, ModelClient review) {
        return new Workflow(List.of(new Workflow.Stage("write", first, "write draft", 2),
                new Workflow.Stage("review", agent(reviewer, review), "review draft", 2)));
    }

    @Test void sharesOnlyPublishedArtifactsAndChecksBeforeCommit() {
        var author = agent(writer, r -> new Decision.Finish("private response", Map.of("draft", "brief [1]")))
                .requiring((r, proposal) -> proposal.changes().getOrDefault("draft", "").contains("[1]"));
        var result = pipeline(author, r -> {
            assertTrue(r.observations().isEmpty());
            assertFalse(r.context().toString().contains("private response"));
            assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("brief [1]")));
            return new Decision.Finish("approved");
        }).run(2);
        assertEquals(COMPLETED, result.status());
        assertEquals(2, result.outcomes().size());
        assertEquals(1, space.snapshot().version());
    }

    @Test void stopsOnRejectionQuestionOrBudgetWithoutStartingReviewer() {
        var rejected = agent(writer, r -> new Decision.Finish("done", Map.of("draft", "invalid")))
                .requiring((r, proposal) -> false);
        assertEquals(REJECTED, pipeline(rejected, r -> fail()).run(2).status());
        assertEquals(0, space.snapshot().version());
        var question = agent(writer, r -> new Decision.Ask("Which source?"));
        assertEquals(NEEDS_INPUT, pipeline(question, r -> fail()).run(2).status());
        var limited = pipeline(agent(writer, r -> new Decision.Finish("ok")), r -> fail()).run(1);
        assertEquals(TURN_LIMIT, limited.status());
        assertEquals("review", limited.nextStage());
    }

    @Test void cancellationDuringAcceptancePreventsPublication() {
        var stop = new AtomicBoolean();
        var author = agent(writer, r -> new Decision.Finish("done", Map.of("draft", "v1")))
                .requiring((r, proposal) -> { stop.set(true); return true; });
        assertEquals(CANCELLED, pipeline(author, r -> fail()).run(2, stop::get).status());
        assertEquals(0, space.snapshot().version());
    }
}
