package online.putl.harness.workflow;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static online.putl.harness.ContextAssembler.artifact;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeIntegrationTest {
    private static boolean contains(ContextAssembler.Context context, String value) {
        return context.blocks().stream().anyMatch(block -> block.text().contains(value));
    }

    @Test
    void nextRoleSeesPublishedResultWithoutPrivateDataOrToolHistory() {
        var space = new Workspace("Update result", "Respect resource permissions",
                Map.of("result", "v1", "private", "hidden value"));
        var runtime = new AgentRuntime(space, new ContextAssembler(4096, b -> b.text().length(),
                List.of(artifact("result", 5, true), artifact("private", 1, false))));
        var producer = new Role("producer", "Update result", Set.of("result"), Set.of("result"));
        var check = new Tool(new Tool.Spec("check", "Check resource", Map.of("key", "Resource key")),
                input -> input.role().readable().contains(input.call().arguments().get("key")),
                input -> "private feedback");
        var tools = new ToolRegistry(List.of(check));
        var call = new Tool.Call("check-1", "check", Map.of("key", "result"));

        var update = runtime.agent(new AgentProfile(producer, Set.of("check")), Environment.empty(), tools, req -> {
            assertTrue(contains(req.context(), "v1"));
            assertFalse(contains(req.context(), "hidden value"));
            assertEquals(List.of(check.spec()), req.tools());
            if (req.turn() == 1) return new Decision.Use(call);
            assertEquals(2, req.turn());
            assertEquals(1, req.observations().size());
            var feedback = req.observations().get(0);
            assertEquals(call, feedback.call());
            assertEquals(Observation.Status.SUCCESS, feedback.status());
            assertEquals("private feedback", feedback.text());
            return new Decision.Finish("Updated", Map.of("result", "v2"));
        }).run("Check and update result", 3);

        assertEquals(RunResult.Status.COMPLETED, update.status());
        var published = space.snapshot();
        assertEquals(1, published.version());
        assertEquals(Map.of("result", "v2", "private", "hidden value"), published.artifacts());

        var consumer = new Role("consumer", "Read result", Set.of("result"), Set.of());
        var read = runtime.agent(new AgentProfile(consumer, Set.of()), Environment.empty(), tools, req -> {
            assertEquals(1, req.turn());
            assertTrue(req.tools().isEmpty());
            assertTrue(req.observations().isEmpty());
            assertTrue(contains(req.context(), "v2"));
            assertFalse(contains(req.context(), "v1"));
            assertFalse(contains(req.context(), "private feedback"));
            assertFalse(contains(req.context(), "hidden value"));
            return new Decision.Finish("Received");
        }).run("Read published result", 2);
        assertEquals(RunResult.Status.COMPLETED, read.status());
        assertEquals("Received", read.message());
        assertEquals(published, space.snapshot());
    }

    @Test
    void readOnlyRunRefreshesFactsAfterToolExecution() {
        var space = new Workspace("Check resource", "Read only", Map.of());
        var before = space.snapshot();
        var runtime = new AgentRuntime(space, new ContextAssembler(4096, b -> b.text().length(), List.of()));
        var ran = new AtomicBoolean();
        Environment environment = () -> new Environment.Snapshot("scope",
                Map.of("state", ran.get() ? "checked" : "pending"), List.of());
        var profile = new AgentProfile(new Role("reader", "Return observation", Set.of(), Set.of()),
                Set.of("check"));
        var check = new Tool(new Tool.Spec("check", "Check resource", Map.of()),
                input -> true, input -> {
                    assertTrue(ran.compareAndSet(false, true), "The check must run only once");
                    return "observed value";
                });

        var result = runtime.agent(profile, environment, new ToolRegistry(List.of(check)), req -> {
            if (req.turn() == 1) {
                assertTrue(contains(req.context(), "pending"));
                assertTrue(req.observations().isEmpty());
                return new Decision.Use(new Tool.Call("check-1", "check", Map.of()));
            }
            assertEquals(2, req.turn());
            assertTrue(contains(req.context(), "checked"));
            assertFalse(contains(req.context(), "pending"));
            assertEquals(1, req.observations().size());
            var evidence = req.observations().get(0);
            assertEquals(Observation.Status.SUCCESS, evidence.status());
            assertEquals("check-1", evidence.call().id());
            return new Decision.Finish(evidence.text());
        }).run("Check and report", 3);

        assertEquals(RunResult.Status.COMPLETED, result.status());
        assertEquals("observed value", result.message());
        assertEquals(before, space.snapshot());
    }
}
