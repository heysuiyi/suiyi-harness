package online.putl.harness.workflow;

import online.putl.harness.*;
import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.*;

import static online.putl.harness.LoopFixture.*;
import static online.putl.harness.ContextAssembler.checkedArtifact;
import static online.putl.harness.core.CompletionChecks.publishes;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class StageContractTest {
    final ArtifactStore space = new ArtifactStore(Map.of(
            "result", "v2", "feedback", "retry", "private", "hidden"));
    final Role role = new Role("processor", "update", Set.of(), Set.of("result", "feedback", "missing"), Set.of("result", "feedback"));

    LoopFixture runtime(int budget, ContextAssembler.Contributor... inputs) {
        return new LoopFixture(space, blocks(budget, inputs));
    }

    AgentLoop agent(LoopFixture runtime, DecisionSource client) {
        return runtime.loop(role, Environment.empty(), new ToolRegistry(List.of()), client);
    }

    @Test void staleInputStopsBeforeTheModelEvenWhenTheWorkspaceHasNotChanged() {
        var runtime = runtime(20, checkedArtifact("result", "v1"::equals));
        var result = agent(runtime, r -> fail()).run("update", 1).result();
        assertEquals(CONFLICT, result.status());
        assertTrue(result.trace().isEmpty());
        assertEquals(0, space.snapshot().version());
    }

    @Test void missingOrHiddenInputsNeverReachThePredicate() {
        for (String key : List.of("missing", "private")) {
            var runtime = runtime(20, checkedArtifact(key, value -> fail()));
            assertEquals(RUNTIME_FAILED, agent(runtime, r -> fail()).run("update", 1).result().status());
        }
    }

    @Test void matchingInputMustFitInFullAndPublicationChecksCompose() {
        var input = checkedArtifact("result", "v2"::equals);
        assertEquals(CONTEXT_LIMIT, agent(runtime(3, input), r -> fail()).run("update", 1).result().status());
        var update = agent(runtime(4, input), request -> {
            assertTrue(request.messages().stream().anyMatch(b -> b.source().equals("result") && b.text().equals("v2")));
            return new Decision.Finish("ok", Map.of("result", "v3", "feedback", "done"));
        }).requiring(publishes("result", "feedback"));
        assertEquals(REJECTED, update.requiring((r, f) -> false).run("update", 1).result().status());
        assertEquals(COMPLETED, update.run("update", 1).result().status());
        assertEquals(1, space.snapshot().version());
        assertEquals(CONFLICT, update.run("update", 1).result().status());
    }

    @Test void staleWorkspaceValuesCannotFillGapsInTheProposedHandoff() {
        String[] keys = {"result", "feedback"};
        var check = publishes(keys);
        keys[0] = "feedback";
        var before = space.snapshot();
        for (var changes : List.of(Map.<String, String>of(), Map.of("feedback", "done"),
                Map.of("result", "v3", "feedback", "  "))) {
            var publish = agent(runtime(10), r -> new Decision.Finish("ok", changes)).requiring(check);
            assertEquals(REJECTED, publish.run("publish", 1).result().status());
            assertEquals(before, space.snapshot());
        }
        assertThrows(IllegalArgumentException.class, () -> publishes());
        assertThrows(IllegalArgumentException.class, () -> publishes("result", " "));
    }
}
