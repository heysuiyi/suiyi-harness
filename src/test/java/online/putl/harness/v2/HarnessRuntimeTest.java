package online.putl.harness.v2;

import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.CompletionChecks;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class HarnessRuntimeTest {
    private static final AgentProfile AUTHOR = new AgentProfile(
            new Role("author", "Draft", Set.of("draft"), Set.of("draft")), Set.of("read"));
    private static final AgentProfile EDITOR = new AgentProfile(
            new Role("editor", "Review", Set.of("draft"), Set.of()), Set.of());

    @Test void sameWorkspaceSupportsIndependentWritingAndExplicitHandoff() {
        var progress = new ArrayList<String>();
        Workspace workspace = c -> {
            c.communication(new Communication() {
                @Override public void progress(Role actor, StreamDelta delta) {
                    progress.add(actor.id() + "/" + delta.text());
                }
            });
            Tool.StreamingHandler handler = (i, stream) -> {
                stream.accept("reading");
                return new Observation.Output("private", List.of(new TextEvidence("article", "v1", "text", 0, 7, 0)));
            };
            c.tool(new Tool(new Tool.Spec("read", "Read article", Map.of()), i -> true, handler));
            c.data(ContextAssembler.artifact("draft", 1, false));
            c.contribute(view -> view.fact("read", String.valueOf(
                    c.reads(view.role()).covers("article", "v1", "text", 0, 7))));
        };
        ModelClient client = r -> {
            String actor = r.context().roleId();
            if (actor.equals("editor")) {
                assertTrue(r.tools().isEmpty());
                assertTrue(r.observations().isEmpty());
                assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("draft") && b.text().equals("shared")));
                assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("@fact/read") && b.text().equals("false")));
                assertFalse(r.context().blocks().toString().contains("private"));
                return new Decision.Finish("approved");
            }
            if (r.turn() == 1) return new Decision.Use(new Tool.Call("1", "read", Map.of()));
            assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("@fact/read") && b.text().equals("true")));
            if (actor.equals("assistant")) return new Decision.Finish("solo");
            return new Decision.Finish("done", Map.of("draft", "shared"));
        };
        var builder = Harness.builder().workspace(workspace).model(client);
        var individual = builder.build();
        var team = builder.runtime(HarnessRuntime.sequence(AUTHOR, EDITOR)).build();
        assertEquals("solo", individual.run("polish").message());
        var result = team.run("review");
        assertEquals("approved", result.message());
        assertEquals(1, result.committedVersion().orElseThrow());
        assertTrue(result.observations().isEmpty());
        assertEquals(List.of("assistant/reading", "author/reading"), progress);
    }

    @Test void incompleteStageOrExhaustedTurnBudgetPreventsHandoff() {
        var builder = Harness.builder().model(r -> {
            assertEquals("author", r.context().roleId());
            return new Decision.Finish("missing draft");
        });
        var team = builder.runtime((task, tools) -> List.of(
                new HarnessRuntime.Stage(AUTHOR, task, CompletionChecks.publishes("draft")),
                new HarnessRuntime.Stage(EDITOR, "review"))).build();
        assertEquals(REJECTED, team.run("draft").status());
        var limited = builder.runtime(HarnessRuntime.sequence(AUTHOR, EDITOR)).maxTurns(1).build();
        assertEquals(TURN_LIMIT, limited.run("draft").status());
    }

    @Test void aCancelledConversationDoesNotContactTheModel() {
        var workspace = Workspace.builder().communication(new Communication() {
            @Override public boolean cancelled() { return true; }
        }).build();
        var assistant = Harness.builder().workspace(workspace).model(r -> fail()).build();
        assertEquals(CANCELLED, assistant.run("stop").status());
    }
}
