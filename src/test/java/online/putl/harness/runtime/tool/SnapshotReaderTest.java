package online.putl.harness.runtime.tool;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.workspace.TextSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotReaderTest {
    final AgentProfile profile = new AgentProfile(new Role("reader", "Inspect", Set.of(), Set.of()), Set.of("read"));

    private Tool.Call call(String version, int start) {
        return new Tool.Call("page-" + start, "read", Map.of(
                "path", "input", "version", version, "start", Integer.toString(start)));
    }

    @Test void readsTheNextPageAcrossASurrogateBoundaryWithoutSendingOtherResources() {
        String content = "abcdefg🌍" + "x".repeat(3000);
        var snapshot = new TextSnapshot(Map.of("input", content, "HIDDEN", "private"), List.of("HIDDEN"));
        var tool = SnapshotReader.tool("read", () -> snapshot,
                i -> i.call().arguments().get("path").equals("input"), 8);
        var runtime = new AgentRuntime(new Workspace("Check", "", Map.of()),
                new ContextAssembler(1024, b -> b.text().length(), List.of()));
        var result = runtime.agent(profile, Environment.empty(), new ToolRegistry(List.of(tool)), request -> {
            if (request.turn() == 1) return new Decision.Use(call("", 0));
            var latest = request.observations().get(request.observations().size() - 1);
            assertEquals(Observation.Status.SUCCESS, latest.status());
            assertFalse(request.context().toString().contains("HIDDEN"));
            if (request.turn() == 2) {
                assertTrue(latest.text().endsWith(" start=0 end=7 next=7\nabcdefg"));
                var span = latest.evidence().get(0);
                String version = span.version();
                assertEquals(new TextEvidence("input", version, "text", 0, 7,
                        latest.text().indexOf('\n') + 1), span);
                return new Decision.Use(call(version, 7));
            }
            assertEquals("PARTIAL version=" + latest.call().arguments().get("version")
                    + " start=7 end=15 next=15\n🌍xxxxxx", latest.text());
            var span = latest.evidence().get(0);
            assertEquals(7, span.start());
            assertEquals(15, span.end());
            assertEquals("🌍xxxxxx", latest.text().substring(span.offset()));
            return new Decision.Finish("done");
        }).run("Read two pages", 3);
        assertEquals(RunResult.Status.COMPLETED, result.status());
        assertEquals(2, result.observations().size());
    }

    @Test void repeatedPageIsOmittedFromBothModelViewsButRemainsInTheRun() {
        var snapshot = new TextSnapshot(Map.of("input", "abcdefgh"), List.of());
        var reader = SnapshotReader.tool("read", () -> snapshot, i -> true, 4);
        var assembler = new ContextAssembler(20, b -> 1, List.of()).omittingCoveredReads(Set.of("read"));
        var runtime = new AgentRuntime(new Workspace("Inspect", "", Map.of()), assembler);
        var result = runtime.agent(profile, Environment.empty(), new ToolRegistry(List.of(reader)), request -> {
            if (request.turn() < 3) {
                return new Decision.Use(new Tool.Call("page-" + request.turn(), "read", call("", 0).arguments()));
            }
            assertEquals(1, request.observations().size());
            assertEquals("page-2", request.observations().get(0).call().id());
            assertFalse(request.context().blocks().stream().anyMatch(b -> b.text().contains("page-1")));
            return new Decision.Finish("ok");
        }).run("inspect", 3);
        assertEquals(RunResult.Status.COMPLETED, result.status());
        assertEquals(List.of("@observation/1"), result.trace().get(2).omitted());
        assertEquals(List.of(1, 2), result.observations().stream().map(Observation::turn).toList());
    }

    @Test void shortPreviewShowsOnlyThePartOfTheBodyThatSurvivedTheHeader() {
        var snapshot = new TextSnapshot(Map.of("input", "012345678🌍"), List.of());
        var reader = SnapshotReader.tool("read", () -> snapshot, i -> true, 16);
        var runtime = new AgentRuntime(new Workspace("Inspect", "", Map.of()),
                new ContextAssembler(10, b -> 1, List.of()), ObservationRenderer.excerpt(4, 2));
        var result = runtime.agent(profile, Environment.empty(), new ToolRegistry(List.of(reader)), request -> {
            if (request.turn() == 1) return new Decision.Use(call("", 0));
            var preview = request.observations().get(0);
            assertEquals(1, preview.evidence().size());
            var tail = preview.evidence().get(0);
            assertEquals(8, tail.start());
            assertEquals(11, tail.end());
            assertEquals("8🌍", preview.text().substring(tail.offset()));
            assertFalse(preview.text().contains("345"));
            return new Decision.Finish("ok");
        }).run("inspect", 2);
        assertEquals(RunResult.Status.COMPLETED, result.status());
        assertEquals(0, result.observations().get(0).evidence().get(0).start());
        assertFalse(result.trace().toString().contains("sha256:"));
    }

    @Test void aContinuationRequiresBothCurrentPermissionAndTheOriginalContentVersion() {
        var current = new AtomicReference<>(new TextSnapshot(Map.of("input", "abcd"), List.of()));
        var granted = new AtomicBoolean(true);
        var fetched = new AtomicInteger();
        var tools = new ToolRegistry(List.of(SnapshotReader.tool("read", () -> {
            fetched.incrementAndGet();
            return current.get();
        }, i -> granted.get(), 2)));
        String version = current.get().readPage("input", null, 0, 2).version();
        var next = call(version, 2);
        assertTrue(tools.invoke(profile, 1, 0, next, () -> false).text().endsWith("end=4 next=EOF\ncd"));
        granted.set(false);
        assertEquals(Observation.Status.DENIED, tools.invoke(profile, 2, 0, next, () -> false).status());
        assertEquals(1, fetched.get());
        granted.set(true);
        current.set(new TextSnapshot(Map.of("input", "z"), List.of()));
        var changed = tools.invoke(profile, 3, 0, next, () -> false);
        assertEquals("CHANGED", changed.text());
        assertTrue(changed.evidence().isEmpty());
        current.set(new TextSnapshot(Map.of(), List.of()));
        var missing = tools.invoke(profile, 4, 0, next, () -> false);
        assertEquals("MISSING", missing.text());
        assertTrue(missing.evidence().isEmpty());
    }

    @Test void revocationAfterReadingCanStopTheFirstDisclosureWithoutLosingTheHostRecord() {
        var granted = new AtomicBoolean(true);
        var snapshot = new TextSnapshot(Map.of("input", "private"), List.of());
        var reader = SnapshotReader.tool("read", () -> snapshot, i -> granted.get(), 16);
        var tools = new ToolRegistry(List.of(reader), (s, p) -> granted.get());
        var runtime = new AgentRuntime(new Workspace("Inspect", "", Map.of()),
                new ContextAssembler(20, b -> 1, List.of()));
        var loop = runtime.agent(profile, Environment.empty(), tools, request -> {
            assertEquals(1, request.turn(), "Revoked output must not reach the client");
            return new Decision.Use(call("", 0));
        }).observing(event -> {
            if (event instanceof RunEvent.ToolFinished) granted.set(false);
        });

        var denied = loop.authorizingRequests(r -> r.observations().isEmpty() || granted.get()).run("read", 2);
        assertEquals(RunResult.Status.DENIED, denied.status());
        assertEquals(1, denied.trace().size());
        assertTrue(denied.observations().get(0).text().endsWith("\nprivate"));
        assertFalse(denied.message().contains("private"));

        granted.set(true);
        var cancelled = loop.run("read", 2, () -> !granted.get());
        assertEquals(RunResult.Status.CANCELLED, cancelled.status());
        assertEquals(denied.trace(), cancelled.trace());
        assertEquals(denied.observations(), cancelled.observations());
    }

    @Test void invalidOffsetsAndUnpinnedContinuationsCannotReturnTextOrLoopAtOneOffset() {
        var snapshot = new TextSnapshot(Map.of("input", "🌍"), List.of());
        assertThrows(IllegalArgumentException.class, () -> SnapshotReader.tool("read", () -> snapshot, i -> true, 1));
        var tools = new ToolRegistry(List.of(SnapshotReader.tool("read", () -> snapshot, i -> true, 2)));
        String version = snapshot.readPage("input", null, 0, 2).version();
        for (var call : List.of(call("", 2), call("", -1), call(version, 1), call(version, 3))) {
            assertEquals(Observation.Status.FAILED, tools.invoke(profile, 1, 0, call, () -> false).status());
        }
    }
}
