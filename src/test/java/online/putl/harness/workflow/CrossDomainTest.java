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

class CrossDomainTest {
    private static boolean contains(ContextAssembler.Context context, String value) {
        return context.blocks().stream().anyMatch(block -> block.text().contains(value));
    }

    @Test
    void reviewerSeesPublishedSlideWithoutDesignerToolHistory() {
        var space = new Workspace("Prepare a deck", "Use the design grid",
                Map.of("slide/2", "title.y=12", "slide/3", "unreleased figures"));
        var runtime = new AgentRuntime(space, new ContextAssembler(4096, b -> b.text().length(),
                List.of(artifact("slide/2", 5, true), artifact("slide/3", 1, false))));
        var designer = new Role("designer", "Fix layout", Set.of("slide/2"), Set.of("slide/2"));
        var layout = new Tool(new Tool.Spec("layout", "Check safe margins", Map.of("page", "Slide key")),
                input -> input.role().readable().contains(input.call().arguments().get("page")),
                input -> "title overlaps header; minY=48");
        var tools = new ToolRegistry(List.of(layout));
        var check = new Tool.Call("check-2", "layout", Map.of("page", "slide/2"));

        var edited = runtime.agent(new AgentProfile(designer, Set.of("layout")), Environment.empty(), tools, req -> {
            assertTrue(contains(req.context(), "title.y=12"));
            assertFalse(contains(req.context(), "unreleased figures"));
            assertEquals(List.of(layout.spec()), req.tools());
            if (req.turn() == 1) return new Decision.Use(check);
            assertEquals(2, req.turn());
            assertEquals(1, req.observations().size());
            var feedback = req.observations().get(0);
            assertEquals(check, feedback.call());
            assertEquals(Observation.Status.SUCCESS, feedback.status());
            assertTrue(feedback.text().contains("minY=48"));
            return new Decision.Finish("Moved title", Map.of("slide/2", "title.y=48"));
        }).run("Check page 2 and correct its title position", 3);

        assertEquals(RunResult.Status.COMPLETED, edited.status());
        var published = space.snapshot();
        assertEquals(1, published.version());
        assertEquals(Map.of("slide/2", "title.y=48", "slide/3", "unreleased figures"), published.artifacts());

        var reviewer = new Role("reviewer", "Review published slides", Set.of("slide/2"), Set.of());
        var reviewed = runtime.agent(new AgentProfile(reviewer, Set.of()), Environment.empty(), tools, req -> {
            assertEquals(1, req.turn());
            assertTrue(req.tools().isEmpty());
            assertTrue(req.observations().isEmpty());
            assertTrue(contains(req.context(), "title.y=48"));
            assertFalse(contains(req.context(), "title overlaps header"));
            assertFalse(contains(req.context(), "unreleased figures"));
            return new Decision.Finish("Accepted");
        }).run("Review page 2", 2);
        assertEquals(RunResult.Status.COMPLETED, reviewed.status());
        assertEquals("Accepted", reviewed.message());
        assertEquals(published, space.snapshot());
    }

    @Test
    void readOnlyInvestigationRebuildsFactsAfterAnIsolatedCheck() {
        var space = new Workspace("Diagnose a clock test", "Do not edit files", Map.of());
        var before = space.snapshot();
        var runtime = new AgentRuntime(space, new ContextAssembler(4096, b -> b.text().length(), List.of()));
        var ran = new AtomicBoolean();
        Environment environment = () -> new Environment.Snapshot("calendar-service",
                Map.of("validation", ran.get() ? "check-complete" : "pending-check"), List.of());
        var profile = new AgentProfile(new Role("investigator", "Report evidence", Set.of(), Set.of()),
                Set.of("verifyZone"));
        var verify = new Tool(new Tool.Spec("verifyZone", "Compare clock fixtures", Map.of()),
                input -> true, input -> {
                    assertTrue(ran.compareAndSet(false, true), "The check must run only once");
                    return "UTC passes; Asia/Shanghai differs by 8 hours";
                });

        var result = runtime.agent(profile, environment, new ToolRegistry(List.of(verify)), req -> {
            if (req.turn() == 1) {
                assertTrue(contains(req.context(), "pending-check"));
                assertTrue(req.observations().isEmpty());
                return new Decision.Use(new Tool.Call("compare", "verifyZone", Map.of()));
            }
            assertEquals(2, req.turn());
            assertTrue(contains(req.context(), "check-complete"));
            assertFalse(contains(req.context(), "pending-check"));
            assertEquals(1, req.observations().size());
            var evidence = req.observations().get(0);
            assertEquals(Observation.Status.SUCCESS, evidence.status());
            assertEquals("compare", evidence.call().id());
            return new Decision.Finish("Timezone mismatch. " + evidence.text());
        }).run("Identify the failure without modifying the project", 3);

        assertEquals(RunResult.Status.COMPLETED, result.status());
        assertEquals("Timezone mismatch. UTC passes; Asia/Shanghai differs by 8 hours", result.message());
        assertEquals(before, space.snapshot());
    }
}
