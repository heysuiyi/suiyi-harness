package online.putl.harness.runtime.memory;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ObservationRendererTest {
    @Test void onlyVerbatimSpansCanAccountForTheTwoEndsOfAnExcerpt() {
        var call = new Tool.Call("id", "read", Map.of());
        var span = new TextEvidence("input", "v1", "text", 10, 20, 0);
        var original = new Observation(1, 0, call, Observation.Status.SUCCESS, "🌍abcxyz🔴", List.of(span));
        var projection = ObservationRenderer.excerpt(4, 2).project(original, 1);
        int tail = projection.text().indexOf("z🔴");
        assertEquals(List.of(new TextEvidence("input", "v1", "text", 10, 13, 0),
                new TextEvidence("input", "v1", "text", 17, 20, tail)), projection.evidence());
        assertFalse(projection.text().contains("bcxy"));
        assertEquals(List.of(span), ObservationRenderer.full().project(original, 1).evidence());
        ObservationRenderer summary = (o, age) -> o.text().substring(2);
        assertTrue(summary.project(original, 1).evidence().isEmpty());
        assertThrows(IllegalArgumentException.class, () ->
                new Observation(1, 0, call, Observation.Status.FAILED, original.text(), List.of(span)));
        for (var invalid : List.of(new TextEvidence("input", "v1", "text", 0, 1, 1),
                new TextEvidence("input", "v1", "text", 0, 1, 0),
                new TextEvidence("input", "v1", "text", 0, 11, 0))) {
            assertThrows(IllegalArgumentException.class, () ->
                    new Observation(1, 0, call, Observation.Status.SUCCESS, original.text(), List.of(invalid)));
        }
    }

    @Test void projectsHistoryBeforeBudgetingAndPreservesTheOriginalForTheHost() {
        var space = new Workspace("inspect logs", "read only", Map.of());
        var assembler = new ContextAssembler(600, b -> b.text().length(), List.of());
        var profile = new AgentProfile(new Role("reader", "explain", Set.of(), Set.of()), Set.of("log"));
        String log = "🟢init" + "x".repeat(1000) + "fail🔴";
        var tools = new ToolRegistry(List.of(new Tool(new Tool.Spec("log", "read", Map.of()),
                i -> true, i -> log)));
        ModelClient client = request -> {
            if (request.turn() == 3) {
                var history = request.observations();
                assertEquals("🟢\n[… 1008 code points omitted …]\n🔴", history.get(0).text());
                assertEquals("🟢init\n[… 1000 code points omitted …]\nfail🔴", history.get(1).text());
                assertFalse(request.context().toString().contains("xxxxxxxx"));
                return new Decision.Finish("found error");
            }
            return new Decision.Use(new Tool.Call("log-" + request.turn(), "log", Map.of()));
        };
        var full = new AgentRuntime(space, assembler).agent(profile, Environment.empty(), tools, client);
        assertEquals(RunResult.Status.CONTEXT_LIMIT, full.run("inspect", 3).status());

        var compact = new AgentRuntime(space, assembler, ObservationRenderer.excerpt(10, 2))
                .agent(profile, Environment.empty(), tools, client).run("inspect", 3);
        assertEquals(RunResult.Status.COMPLETED, compact.status());
        assertEquals(log, compact.observations().get(0).text());
        assertEquals(2, compact.observations().size());
    }
}
