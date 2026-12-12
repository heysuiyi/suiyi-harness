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
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ObservationRendererTest {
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
