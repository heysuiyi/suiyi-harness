package online.putl.harness.workflow;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.core.CompletionChecks;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.tool.SnapshotReader;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import online.putl.harness.runtime.workspace.TextSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class EvidenceContractTest {
    private final Workspace space = new Workspace("check", "", Map.of());
    private final String input = "a".repeat(250) + "error" + "b".repeat(800);
    private final AtomicReference<TextSnapshot> current =
            new AtomicReference<>(new TextSnapshot(Map.of("input", input), List.of()));
    private final String version = current.get().readPage("input", null, 0, 2).version();

    private Decision.Use read(int start, String expected) {
        return new Decision.Use(new Tool.Call("page-" + start, "read",
                Map.of("path", "input", "version", expected, "start", Integer.toString(start))));
    }

    private AgentLoop agent(boolean fetchMiddle, boolean changeVersion) {
        var profile = new AgentProfile(new Role("processor", "check", Set.of("input", "result"), Set.of("result")),
                Set.of("read"));
        var tools = new ToolRegistry(List.of(SnapshotReader.tool("read", current::get,
                i -> i.role().readable().contains(i.call().arguments().get("path")), 512)));
        var runtime = new AgentRuntime(space, new ContextAssembler(2000, b -> b.text().length(), List.of()),
                ObservationRenderer.excerpt(320, 100));
        return runtime.agent(profile, Environment.empty(), tools, request -> {
            if (request.turn() == 1) return read(0, "");
            if (request.turn() == 2) {
                var preview = request.observations().get(0);
                assertFalse(preview.text().contains("error"));
                assertEquals(2, preview.evidence().size());
                if (changeVersion) current.set(new TextSnapshot(Map.of("input", input + "x"), List.of()));
                if (fetchMiddle) return read(250, preview.text().split(" ")[1].substring("version=".length()));
            } else {
                var latest = request.observations().get(request.observations().size() - 1);
                if (changeVersion) assertEquals("CHANGED", latest.text());
                else assertTrue(latest.text().contains("error"));
            }
            // Even an accurate-looking claim cannot supply its own evidence.
            return new Decision.Finish("input[250,255)", Map.of("result", "error"));
        }).requiring(CompletionChecks.publishes("result"))
                .requiring(CompletionChecks.shows("read", "input", version, "text", 250, 255));
    }

    @Test void onlyTheSameVersionVisibleInTheFinalRequestCanSupportTheProposal() {
        var preview = agent(false, false).run("inspect", 3);
        assertEquals(REJECTED, preview.status());
        assertTrue(preview.observations().get(0).text().contains("error"));
        assertEquals(0, space.snapshot().version());

        var checked = agent(true, false).run("inspect", 3);
        assertEquals(COMPLETED, checked.status());
        assertEquals("error", space.snapshot().artifacts().get("result"));
    }

    @Test void changedResourceAndUnsupportedRepresentationsCannotSatisfyTheCheck() {
        assertEquals(REJECTED, agent(true, false)
                .requiring(CompletionChecks.shows("read", "input", version, "summary", 250, 255))
                .run("inspect", 3).status());
        assertEquals(REJECTED, agent(true, true).run("inspect", 3).status());
        assertEquals(0, space.snapshot().version());
        assertThrows(IllegalArgumentException.class, () ->
                CompletionChecks.shows("read", "input", version, "text", 250, 250));
    }
}
