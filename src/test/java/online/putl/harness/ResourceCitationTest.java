package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.RunResult;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ResourceCitationTest {
    private final ResourceRef ref = new ResourceRef("w", new ResourceId("main", "private-key"),
            Optional.of("v7"), Optional.of(new Selector("part", "3")));
    private final TaskRequest input = new TaskRequest("check", List.of(ref), WorkspaceFocus.EMPTY);
    private final Role reader = new Role("reader", "", Set.of("inspect"));
    private final AtomicBoolean allowCite = new AtomicBoolean(true);

    private Harness.Builder app(String output) {
        return Harness.builder().workspace(Workspace.builder()
                .provider("main", b -> (access, requested) -> {
                    assertEquals(ref, requested);
                    if (access.purpose() == ResourceAccess.Purpose.CITE && !allowCite.get()) return Optional.empty();
                    return Optional.of(new Resource(ref, new ResourceDescriptor("t", "A", "")));
                })
                .resource("operations", c -> c.tool(c.resourceTools().on("main",
                        new Tool.Spec("inspect", "inspect", Map.of("ref", "target")),
                        call -> true, call -> call.observed(ref, output)))).build());
    }

    private Decision read(ModelRequest request) {
        return new Decision.Use(new Tool.Call("c" + request.turn(), "inspect",
                Map.of("ref", request.resources().targets().get(0).token())));
    }

    private RunResult run(Harness.Builder builder) {
        try (var h = builder.build().openWorkspace("w", "owner"); var s = h.openSession()) {
            return s.run(input);
        }
    }

    @Test void newRevisionDoesNotReplaceAnAuthorizedHistoricalCitation() {
        for (boolean keepHistory : List.of(true, false)) {
            var advanced = new AtomicBoolean();
            var workspace = Workspace.builder().provider("main", b -> (access, requested) -> {
                assertEquals(ref, requested);
                if (advanced.get() && !keepHistory) throw new ResourceConflictException();
                return Optional.of(new Resource(ref, new ResourceDescriptor("t", "A", "")));
            }).resource("ops", c -> c.tool(c.resourceTools().on("main",
                    new Tool.Spec("inspect", "inspect", Map.of("ref", "target")), call -> true, call -> {
                        var read = call.observed(ref, "v7 content");
                        advanced.set(true);
                        return read;
                    }))).build();
            var result = run(Harness.builder().workspace(workspace).model(r -> {
                if (r.turn() == 1) return read(r);
                assertTrue(keepHistory);
                assertEquals("v7 content", r.sourceText("c1").orElseThrow());
                return new Decision.Finish("ok").citing(r.resources().sources().get("c1"));
            }));
            assertEquals(keepHistory ? COMPLETED : CONFLICT, result.status());
            assertEquals(keepHistory ? 2 : 1, result.trace().size());
            assertEquals(keepHistory ? List.of(new Citation(ref, "inspect")) : List.of(), result.citations());
        }
    }

    @Test
    void onlyVerifiedLocationsReachAcceptanceAndDeliveryAlongsideMetadataAndValues() {
        var expected = List.of(new Citation(ref, "inspect"));
        var result = run(app("summary").runtime((t, names) -> List.of(
                new HarnessRuntime.Stage(reader, t, (request, proposal) -> proposal.citations().equals(expected))))
                .model(r -> {
                    if (r.turn() <= 2) return read(r);
                    var tokens = r.resources().sources();
                    assertNotEquals(tokens.get("c1"), tokens.get("c2"));
                    var finish = new Decision.Finish("done").citing(tokens.get("c2"), tokens.get("c1"))
                            .withValue(12).withMetadata("usage");
                    assertTrue(finish.citations().isEmpty());
                    return finish;
                }));
        assertEquals(COMPLETED, result.status());
        assertEquals(expected, result.citations());
        assertEquals(expected, result.withEarlierMetadata(List.of("first")).citations());
        assertEquals(12, result.value(Integer.class).orElseThrow());
        assertEquals(List.of("usage"), result.metadata(String.class));
        assertFalse(result.toString().contains("private-key"));
        assertThrows(UnsupportedOperationException.class, result.citations()::clear);
    }

    @Test
    void fabricatedSourceAndUnverifiedHostCopiesNeverBypassValidation() {
        var fake = new Decision.Finish("untrusted").citing("fake")
                .resolveCitations(id -> Optional.of(new Citation(ref, "inspect"))).orElseThrow();
        var result = run(app("summary").model(r -> fake));
        assertEquals(REJECTED, result.status());
        assertTrue(result.citations().isEmpty());
        var raw = Harness.builder().model(r -> fake).build().run("no workspace");
        assertEquals(REJECTED, raw.status());
    }

    @Test
    void rejectedAcceptanceCommitAndDisclosureReturnNoCitations() {
        for (var expected : List.of(REJECTED, DENIED)) {
            var result = run(app("summary").runtime((t, names) -> List.of(
                    new HarnessRuntime.Stage(reader, t, (r, f) -> expected != REJECTED)))
                    .model(r -> r.turn() == 1 ? read(r)
                            : new Decision.Finish("done", Map.of("unwritable", "x")).citing(r.resources().sources().get("c1"))));
            assertEquals(expected, result.status());
            assertTrue(result.citations().isEmpty());
        }
        allowCite.set(false);
        var denied = run(app("summary").model(r -> r.turn() == 1 ? read(r)
                : new Decision.Finish("done").citing(r.resources().sources().get("c1"))));
        assertEquals(DENIED, denied.status());
        assertTrue(denied.citations().isEmpty());
    }

    @Test
    void sourceTextKeepsLineBreaksAndUserContentThatResemblesSourceMetadata() {
        String payload = "source=not-a-token\n正文第一行\r\n正文第二行\n";
        var result = run(app(payload).model(r -> {
            if (r.turn() == 1) return read(r);
            assertTrue(r.sourceText("unknown").isEmpty());
            assertEquals(payload, r.sourceText("c1").orElseThrow());
            return new Decision.Finish("ok").citing(r.resources().sources().get("c1"));
        }));
        assertEquals(COMPLETED, result.status());
    }

    @Test
    void rewritingAnObservationWithdrawsItsSourceEvenWhenTheExchangeStillFits() {
        var directory = new ResourceDirectory("w", "owner", Map.of("main", (access, requested) ->
                Optional.of(new Resource(ref, new ResourceDescriptor("type", "A", "")))));
        var stage = new StageResources(directory, reader, List.of(ref), event -> {});
        var assembler = new ContextAssembler(4000, b -> b.text().length(), List.of());
        var turn = new WorkspaceTurn(new ArtifactStore(Map.of()), assembler, reader, Environment.empty().inspect(),
                Set.of(), new ToolRegistry(List.of()), ObservationRenderer.excerpt(8, 8), e -> {}, stage);
        var request = turn.prepare("read", 1, 3, List.of(), () -> false);
        var call = ((Decision.Use) read(request)).call();
        var bound = stage.call(new Tool.Invocation(reader, call, () -> false, Optional.empty()));
        String text = "private middle of the observation";
        stage.record(bound, bound.observed(ref, text));
        var observation = new Observation(1, 0, call, Observation.Status.SUCCESS, text);
        turn.observed(observation);
        var next = turn.prepare("read", 2, 3, List.of(observation), () -> false);
        assertEquals(1, next.observations().size());
        assertTrue(next.resources().sources().isEmpty());
        assertTrue(next.sourceText("c1").isEmpty());
    }

    @Test
    void budgetedOutSourceIsInvalidEvenThoughRawHistoryContainsTheFeedback() {
        var earlier = new AtomicReference<String>();
        var result = run(app("a".repeat(500)).contextBudget(1000).model(r -> {
            if (r.turn() == 1) return read(r);
            if (r.turn() == 2) {
                earlier.set(r.resources().sources().get("c1"));
                return read(r);
            }
            assertEquals(Set.of("c2"), r.resources().sources().keySet());
            assertEquals(1, r.observations().size());
            return new Decision.Finish("stale").citing(earlier.get());
        }));
        assertEquals(REJECTED, result.status());
        assertEquals(2, result.observations().size());
        assertTrue(result.citations().isEmpty());
    }

    @Test
    void aSecondStageCannotInheritPrivateFeedbackOrReplayItsAliases() {
        var earlier = new AtomicReference<String>();
        var result = run(app("summary").runtime(HarnessRuntime.sequence(reader, new Role("second", "", Set.of())))
                .model(r -> {
                    if (r.context().roleId().equals("second")) {
                        assertTrue(r.resources().targets().isEmpty());
                        assertTrue(r.resources().sources().isEmpty());
                        return new Decision.Finish("invalid").citing(earlier.get());
                    }
                    if (r.turn() == 1) return read(r);
                    earlier.set(r.resources().sources().get("c1"));
                    return new Decision.Finish("ok").citing(earlier.get());
                }));
        assertEquals(REJECTED, result.status());
        assertTrue(result.citations().isEmpty());
        assertTrue(result.observations().isEmpty());
    }

    @Test
    void directCompletionCanOnlyCiteWhatWasAlreadyVisible() {
        var selected = new AtomicReference<String>();
        var tool = Tool.responding(new Tool.Spec("end", "finish", Map.of()), i -> true,
                (i, progress) -> Tool.Result.complete(new Decision.Finish("done").citing(selected.get())));
        var result = run(app("summary").tool(tool).model(r -> {
            if (r.turn() == 1) return read(r);
            selected.set(r.resources().sources().get("c1"));
            return new Decision.Use(new Tool.Call("end", "end", Map.of()));
        }));
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(new Citation(ref, "inspect")), result.citations());
        selected.set("unknown");
        assertEquals(REJECTED, run(app("summary").tool(tool)
                .model(r -> new Decision.Use(new Tool.Call("end", "end", Map.of())))).status());
    }
}
