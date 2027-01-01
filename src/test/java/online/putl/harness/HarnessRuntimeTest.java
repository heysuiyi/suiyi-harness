package online.putl.harness;

import online.putl.harness.client.*;
import online.putl.harness.core.CompletionChecks;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.ToolFixture.*;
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
            c.tool(Tool.of(spec("read", "Read article"), i -> true, handler));
            c.data(ContextAssembler.artifact("draft", 1, false));
            c.contribute(view -> view.fact("read", String.valueOf(
                    c.reads(view.role()).covers("article", "v1", "text", 0, 7))));
        };
        DecisionSource client = r -> {
            String actor = r.context().roleId();
            if (actor.equals("editor")) {
                assertTrue(r.tools().isEmpty());
                assertTrue(r.observations().isEmpty());
                assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("draft") && b.text().equals("shared")));
                assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("@fact/read") && b.text().equals("false")));
                assertFalse(r.context().blocks().toString().contains("private"));
                return new Decision.Finish("approved");
            }
            if (r.turn() == 1) return useTool("1", "read");
            assertTrue(r.messages().stream().anyMatch(b -> b.source().equals("@fact/read") && b.text().equals("true")));
            if (actor.equals("assistant")) return new Decision.Finish("solo");
            return new Decision.Finish("done", Map.of("draft", "shared"));
        };
        var builder = Harness.builder().workspace(workspace).decisions(client);
        var individual = builder.build();
        var team = builder.runtime(HarnessRuntime.sequence(AUTHOR, EDITOR)).build();
        assertEquals("solo", individual.run("polish").result().message());
        var result = team.run("review").result();
        assertEquals("approved", result.message());
        assertEquals(1, result.committedVersion().orElseThrow());
        assertTrue(result.observations().isEmpty());
        assertEquals(List.of("assistant/reading", "author/reading"), progress);
    }

    @Test void incompleteStageOrExhaustedTurnBudgetPreventsHandoff() {
        var builder = Harness.builder().decisions(r -> {
            assertEquals("author", r.context().roleId());
            return new Decision.Finish("missing draft");
        });
        var team = builder.runtime((task, tools) -> List.of(
                new HarnessRuntime.Stage(AUTHOR, task, CompletionChecks.publishes("draft")),
                new HarnessRuntime.Stage(EDITOR, "review"))).build();
        assertEquals(REJECTED, team.run("draft").result().status());
        var limited = builder.runtime(HarnessRuntime.sequence(AUTHOR, EDITOR)).maxTurns(1).build();
        var stopped = limited.run("draft").result();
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
                .decisions(r -> {
                    if (r.context().roleId().equals("author")) {
                        return published.getAndSet(true) ? new Decision.Finish("unchanged")
                                : new Decision.Finish("done", Map.of("draft", "first draft"));
                    }
                    return new Decision.Finish(r.messages().stream().filter(b -> b.source().equals("draft"))
                            .map(ContextAssembler.Block::text).findFirst().orElse("missing"));
                }).build();
        try (var session = team.conversation()) {
            assertEquals("first draft", session.prompt("first").result().message());
            assertEquals("missing", session.prompt("second").result().message());
        }
    }

    @Test void equalIdsWithDifferentToolGrantsCannotShareReadProof() {
        var reader = new Role("assistant", "help", Set.of("read"));
        var editor = new Role("assistant", "help", Set.of("edit"));
        var read = Tool.of(spec("read", "read"), i -> true,
                (Tool.Reader) i -> new Observation.Output("text", List.of(new TextEvidence("doc", "1", "text", 0, 4, 0))));
        var edit = Tool.of(spec("edit", "edit"), i -> true, i -> fail("Unverified edit"));
        var team = Harness.builder().tool(read).tool(edit).runtime(HarnessRuntime.sequence(reader, editor))
                .workspace(c -> c.guard(i -> i.call().name().equals("read")
                        || c.reads(i.role()).covers("doc", "1", "text", 0, 4)))
                .decisions(r -> {
                    var name = r.tools().get(0).name();
                    if (r.turn() == 1) return useTool("call", name);
                    return new Decision.Finish(r.observations().get(0).status().name());
                }).build();
        assertEquals("DENIED", team.run("edit").result().message());
    }

    @Test void stagePreviewsAreRoutedByRoleAndRemainPrivate() {
        var received = new ArrayList<StreamDelta>();
        var actors = new ArrayList<Role>();
        StreamingDecisionSource model = (request, emit) -> {
            assertTrue(request.observations().isEmpty());
            assertFalse(request.messages().toString().contains("private"));
            emit.accept("private");
            return new Decision.Finish("done");
        };
        var team = Harness.builder().decisions(model).maxTurns(2).runtime(HarnessRuntime.sequence(AUTHOR, EDITOR))
                .workspace(c -> c.communication(new Communication() {
                    @Override public void progress(Role actor, StreamDelta delta) {
                        actors.add(actor);
                        received.add(delta);
                    }
                })).build();
        assertEquals(COMPLETED, team.run("review").result().status());
        assertEquals(List.of(AUTHOR, EDITOR), actors);
        assertNotEquals(received.get(0).runId(), received.get(1).runId());
        assertTrue(received.stream().allMatch(delta -> delta.turn() == 1));
    }

    @Test void disconnectOrCancellationPreventsHandoff() {
        var stop = new AtomicBoolean();
        var calls = new AtomicInteger();
        StreamingDecisionSource model = (request, emit) -> {
            calls.incrementAndGet();
            emit.accept("preview");
            return new Decision.Finish("draft");
        };
        var builder = Harness.builder().decisions(model).runtime(HarnessRuntime.sequence(AUTHOR, EDITOR));
        var broken = builder.workspace(c -> c.communication(new Communication() {
            @Override public void progress(Role actor, StreamDelta delta) { throw new IllegalStateException(); }
        })).build();
        assertEquals(RUNTIME_FAILED, broken.run("review").result().status());
        var cancelled = builder.workspace(c -> c.communication(new Communication() {
            @Override public boolean cancelled() { return stop.get(); }
        })).runtime((task, tools) -> List.of(new HarnessRuntime.Stage(AUTHOR, task, (r, f) -> {
            stop.set(true);
            return true;
        }), new HarnessRuntime.Stage(EDITOR, task))).build();
        assertEquals(CANCELLED, cancelled.run("review").result().status());
        assertEquals(2, calls.get());
    }

    @Test void theSameStageInstanceCanRunTwiceWithoutSharingPrivateHistory() {
        var calls = new AtomicInteger();
        var stage = new HarnessRuntime.Stage(AUTHOR, "draft");
        var team = Harness.builder().decisions(r -> new Decision.Finish("done " + calls.incrementAndGet()))
                .runtime((task, tools) -> List.of(stage, stage)).build();
        assertEquals("done 2", team.run("run").result().message());
    }

    @Test void aCancelledConversationDoesNotContactTheModel() {
        var workspace = Workspace.builder().communication(c -> new Communication() {
            @Override public boolean cancelled() { return true; }
        }).build();
        var assistant = Harness.builder().workspace(workspace).decisions(r -> fail()).build();
        assertEquals(CANCELLED, assistant.run("stop").result().status());
    }

    @Test void eachOpenBindsTheChannelForItsOwnConversation() {
        var workspace = Workspace.builder().communication(c -> {
            var conversation = c.input(String.class);
            return new Communication() {
                @Override public boolean cancelled() { return conversation.equals("stopped"); }
            };
        }).build();
        var harness = Harness.builder().workspace(workspace).decisions(r -> new Decision.Finish("ok")).build();
        try (var first = harness.conversation("stopped"); var second = harness.conversation("active")) {
            assertEquals(CANCELLED, first.prompt("first").result().status());
            assertEquals(COMPLETED, second.prompt("second").result().status());
        }
    }
}
