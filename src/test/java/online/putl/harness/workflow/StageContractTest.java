package online.putl.harness.workflow;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.orchestration.Workflow;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static online.putl.harness.ContextAssembler.checkedArtifact;
import static online.putl.harness.core.CompletionChecks.publishes;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class StageContractTest {
    final Workspace space = new Workspace("process", "rules", Map.of(
            "result", "v2", "feedback", "retry", "private", "hidden"));
    final Role role = new Role("processor", "update", Set.of("result", "feedback", "missing"),
            Set.of("result", "feedback"));

    AgentRuntime runtime(int budget, ContextAssembler.Contributor... inputs) {
        return new AgentRuntime(space, new ContextAssembler(budget, b -> 1, List.of(inputs)));
    }

    AgentLoop agent(AgentRuntime runtime, ModelClient client) {
        return runtime.agent(new AgentProfile(role, Set.of()), Environment.empty(), new ToolRegistry(List.of()), client);
    }

    @Test void staleInputStopsBeforeTheModelEvenWhenTheWorkspaceHasNotChanged() {
        var runtime = runtime(20, checkedArtifact("result", "v1"::equals));
        var error = assertThrows(ConcurrentModificationException.class, () -> runtime.prepare(role, "update"));
        assertFalse(error.getMessage().contains("v2"));
        var result = agent(runtime, r -> fail()).run("update", 1);
        assertEquals(CONFLICT, result.status());
        assertTrue(result.trace().isEmpty());
        assertEquals(0, space.snapshot().version());
    }

    @Test void missingOrHiddenInputsNeverReachThePredicate() {
        for (String key : List.of("missing", "private")) {
            var runtime = runtime(20, checkedArtifact(key, value -> fail()));
            assertThrows(IllegalStateException.class, () -> runtime.prepare(role, "update"));
            assertEquals(RUNTIME_FAILED, agent(runtime, r -> fail()).run("update", 1).status());
        }
    }

    @Test void matchingInputMustFitInFullAndPublicationChecksCompose() {
        var input = checkedArtifact("result", "v2"::equals);
        assertEquals(CONTEXT_LIMIT, agent(runtime(5, input), r -> fail()).run("update", 1).status());
        var update = agent(runtime(6, input), request -> {
            assertTrue(request.messages().stream().anyMatch(b -> b.source().equals("result") && b.text().equals("v2")));
            return new Decision.Finish("ok", Map.of("result", "v3", "feedback", "done"));
        }).requiring(publishes("result", "feedback"));
        assertEquals(REJECTED, update.requiring((r, f) -> false).run("update", 1).status());
        assertEquals(COMPLETED, update.run("update", 1).status());
        assertEquals(1, space.snapshot().version());
        assertEquals(CONFLICT, update.run("update", 1).status());
    }

    @Test void staleWorkspaceValuesCannotFillGapsInTheProposedHandoff() {
        String[] keys = {"result", "feedback"};
        var check = publishes(keys);
        keys[0] = "feedback";
        var before = space.snapshot();
        for (var changes : List.of(Map.<String, String>of(), Map.of("feedback", "done"),
                Map.of("result", "v3", "feedback", "  "))) {
            var publish = agent(runtime(10), r -> new Decision.Finish("ok", changes)).requiring(check);
            var pipeline = new Workflow(List.of(
                    new Workflow.Stage("publish", publish, "publish", 1),
                    new Workflow.Stage("consume", agent(runtime(10), r -> fail()), "consume", 1)));
            var result = pipeline.run(2);
            assertEquals(REJECTED, result.status());
            assertEquals("publish", result.nextStage());
            assertEquals(before, space.snapshot());
        }
        assertThrows(IllegalArgumentException.class, () -> publishes());
        assertThrows(IllegalArgumentException.class, () -> publishes("result", " "));
    }
}
