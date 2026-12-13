package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.core.CompletionChecks;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class HarnessRuntimeTest {
    private static final Role AUTHOR = new Role("author", "Draft", Set.of("read"), Set.of("draft"), Set.of("draft"));
    private static final Role EDITOR = new Role("editor", "Review", Set.of(), Set.of("draft"), Set.of());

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
        var stopped = limited.run("draft");
        assertEquals(TURN_LIMIT, stopped.status());
        assertFalse(stopped.message().contains("missing draft"));
        assertTrue(stopped.observations().isEmpty());
        assertTrue(stopped.trace().isEmpty());
        assertTrue(stopped.committedVersion().isEmpty());
    }

    @Test void aNewTaskNeverInheritsThePreviousDraft() {
        var published = new AtomicBoolean();
        var team = Harness.builder().runtime(HarnessRuntime.sequence(AUTHOR, EDITOR))
                .workspace(c -> c.data(ContextAssembler.artifact("draft", 1, false)))
                .model(r -> {
                    if (r.context().roleId().equals("author")) {
                        return published.getAndSet(true) ? new Decision.Finish("unchanged")
                                : new Decision.Finish("done", Map.of("draft", "first draft"));
                    }
                    return new Decision.Finish(r.messages().stream().filter(b -> b.source().equals("draft"))
                            .map(ContextAssembler.Block::text).findFirst().orElse("missing"));
                }).build();
        try (var session = team.open()) {
            assertEquals("first draft", session.run("first").message());
            assertEquals("missing", session.run("second").message());
        }
    }

    @Test void equalIdsWithDifferentToolGrantsCannotShareReadProof() {
        var reader = new Role("assistant", "help", Set.of("read"));
        var editor = new Role("assistant", "help", Set.of("edit"));
        var read = new Tool(new Tool.Spec("read", "read", Map.of()), i -> true,
                (Tool.Reader) i -> new Observation.Output("text", List.of(new TextEvidence("doc", "1", "text", 0, 4, 0))));
        var edit = new Tool(new Tool.Spec("edit", "edit", Map.of()), i -> true, i -> fail("Unverified edit"));
        var team = Harness.builder().tool(read).tool(edit).runtime(HarnessRuntime.sequence(reader, editor))
                .workspace(c -> c.guard(i -> i.call().name().equals("read")
                        || c.reads(i.role()).covers("doc", "1", "text", 0, 4)))
                .model(r -> {
                    var name = r.tools().get(0).name();
                    if (r.turn() == 1) return new Decision.Use(new Tool.Call("call", name, Map.of()));
                    return new Decision.Finish(r.observations().get(0).status().name());
                }).build();
        assertEquals("DENIED", team.run("edit").message());
    }

    @Test void stagePreviewsAreRoutedByRoleAndRemainPrivate() {
        var received = new ArrayList<StreamDelta>();
        var actors = new ArrayList<Role>();
        StreamingModelClient model = (request, emit) -> {
            assertTrue(request.observations().isEmpty());
            assertFalse(request.messages().toString().contains("private"));
            emit.accept("private");
            return new Decision.Finish("done");
        };
        var team = Harness.builder().model(model).maxTurns(2).runtime(HarnessRuntime.sequence(AUTHOR, EDITOR))
                .workspace(c -> c.communication(new Communication() {
                    @Override public void progress(Role actor, StreamDelta delta) {
                        actors.add(actor);
                        received.add(delta);
                    }
                })).build();
        assertEquals(COMPLETED, team.run("review").status());
        assertEquals(List.of(AUTHOR, EDITOR), actors);
        assertNotEquals(received.get(0).runId(), received.get(1).runId());
        assertTrue(received.stream().allMatch(delta -> delta.turn() == 1));
    }

    @Test void disconnectOrCancellationPreventsHandoff() {
        var stop = new AtomicBoolean();
        var calls = new AtomicInteger();
        StreamingModelClient model = (request, emit) -> {
            calls.incrementAndGet();
            emit.accept("preview");
            return new Decision.Finish("draft");
        };
        var builder = Harness.builder().model(model).runtime(HarnessRuntime.sequence(AUTHOR, EDITOR));
        var broken = builder.workspace(c -> c.communication(new Communication() {
            @Override public void progress(Role actor, StreamDelta delta) { throw new IllegalStateException(); }
        })).build();
        assertEquals(RUNTIME_FAILED, broken.run("review").status());
        var cancelled = builder.workspace(c -> c.communication(new Communication() {
            @Override public boolean cancelled() { return stop.get(); }
        })).runtime((task, tools) -> List.of(new HarnessRuntime.Stage(AUTHOR, task, (r, f) -> {
            stop.set(true);
            return true;
        }), new HarnessRuntime.Stage(EDITOR, task))).build();
        assertEquals(CANCELLED, cancelled.run("review").status());
        assertEquals(2, calls.get());
    }

    @Test void theSameStageInstanceCanRunTwiceWithoutSharingPrivateHistory() {
        var calls = new AtomicInteger();
        var stage = new HarnessRuntime.Stage(AUTHOR, "draft");
        var team = Harness.builder().model(r -> new Decision.Finish("done " + calls.incrementAndGet()))
                .runtime((task, tools) -> List.of(stage, stage)).build();
        assertEquals("done 2", team.run("run").message());
    }

    @Test void aCancelledConversationDoesNotContactTheModel() {
        var workspace = Workspace.builder().communication(c -> new Communication() {
            @Override public boolean cancelled() { return true; }
        }).build();
        var assistant = Harness.builder().workspace(workspace).model(r -> fail()).build();
        assertEquals(CANCELLED, assistant.run("stop").status());
    }

    @Test void eachOpenBindsTheChannelForItsOwnConversation() {
        var workspace = Workspace.builder().communication(c -> {
            var conversation = c.input(String.class);
            return new Communication() {
                @Override public boolean cancelled() { return conversation.equals("stopped"); }
            };
        }).build();
        var harness = Harness.builder().workspace(workspace).model(r -> new Decision.Finish("ok")).build();
        try (var first = harness.open("stopped"); var second = harness.open("active")) {
            assertEquals(CANCELLED, first.run("first").status());
            assertEquals(COMPLETED, second.run("second").status());
        }
    }
}
