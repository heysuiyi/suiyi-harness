package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.config.ToolFailurePolicy;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.module.WorkspaceModule;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

/** A host fixture. Selection, permissions and confirmation belong to the application. */
class WritingModulesTest {
    private static final Role WRITER = new Role("writer", "", Set.of("read_title", "propose", "search"));
    private static final HarnessOptions OPTIONS = HarnessOptions.builder()
            .runtime(r -> r.maxTurns(2).maxConflictReplans(0))
            .tools(t -> t.failurePolicy(ToolFailurePolicy.STOP))
            .context(c -> c.maxContextUnits(16_384)).build();

    private static final class Message implements Communication {
        final Optional<String> target;
        final List<String> updates = new ArrayList<>();
        final boolean hasProposals;
        String selected;
        int version = 1;
        boolean readable = true, sendable = true, writable = true;
        boolean read, searched;
        String pending;
        int writes;
        Runnable afterRead = () -> {};

        Message(String selected, boolean hasProposals) {
            this.selected = selected;
            this.hasProposals = hasProposals;
            target = Optional.ofNullable(selected).map(key -> key + "/" + version);
        }

        boolean canRead(String original) {
            return readable && original.equals(selected + "/" + version);
        }

        boolean confirm(String reference) {
            var original = target.orElseThrow();
            if (!reference.equals(pending) || !writable || !canRead(original)) {
                return false;
            }
            pending = null;
            version++;
            writes++;
            return true;
        }

        @Override public void progress(Role actor, StreamDelta delta) { updates.add(delta.text()); }
    }

    private static final WorkspaceModule BINDING = w -> w.resource(Message.class, c -> c.input(Message.class))
            .communication(c -> c.input(Message.class));

    private static final WorkspaceModule READ = w -> w.resource("reader", c -> {
        var message = c.get(Message.class);
        if (message.target.isEmpty()) return;
        var target = message.target.get();
        var spec = new Tool.Spec("read_title", "Read title", Map.of());
        c.contribute(v -> {
            if (message.read || message.searched || !message.canRead(target)) v.disable(spec.name());
            else v.target(spec.name(), target);
        });
        c.tool(Tool.responding(spec, i -> i.target().filter(target::equals).isPresent() && message.canRead(target),
                (i, progress) -> {
                    if (!message.canRead(target)) return Tool.Result.denied();
                    message.read = true;
                    var title = "title/" + target;
                    progress.accept("read/" + target);
                    message.afterRead.run();
                    return Tool.Result.next(new Observation.Output(title));
                }));
        c.authorizingRequests(request -> request.observations().stream()
                .noneMatch(o -> o.call().name().equals(spec.name()) && o.status() == Observation.Status.SUCCESS)
                || message.canRead(target) && message.sendable);
    }, Message.class);

    private static final WorkspaceModule PROPOSALS = w -> w.resource("approval", c -> {
        var message = c.get(Message.class);
        if (!message.hasProposals || message.target.isEmpty()) return;
        var target = message.target.get();
        c.contribute(v -> {
            if (message.read && !message.searched && message.writable && message.canRead(target)) {
                v.target("propose", target);
            } else v.disable("propose");
        });
        c.tool(Tool.responding(new Tool.Spec("propose", "Request approval", Map.of()),
                i -> i.target().filter(target::equals).isPresent() && message.writable && message.canRead(target),
                (i, progress) -> {
                    message.pending = "pending/" + target;
                    return Tool.Result.pause(message.pending);
                }));
    }, Message.class);

    private static final WorkspaceModule SEARCH = w -> w.resource("search", c -> {
        var message = c.get(Message.class);
        c.contribute(v -> { if (message.read || message.searched) v.disable("search"); });
        c.tool(new Tool(new Tool.Spec("search", "Search", Map.of()), i -> !message.searched && !message.read, i -> {
            message.searched = true;
            return "results";
        }));
    }, Message.class);

    private static Harness assistant(ModelClient model, WorkspaceModule... optional) {
        var workspace = Workspace.builder().install(BINDING).install(READ);
        for (var module : optional) workspace.install(module);
        return Harness.builder().options(OPTIONS).model(model).workspace(workspace.build())
                .runtime(HarnessRuntime.sequence(WRITER)).build();
    }

    private static Decision.Use use(String name) { return new Decision.Use(new Tool.Call(name, name, Map.of())); }

    private static Set<String> visible(ModelRequest r) {
        return r.tools().stream().map(Tool.Spec::name).collect(Collectors.toSet());
    }

    @Test void revocationOrSelectionChangesBlockTheFirstRequestContainingTheTitle() {
        var sent = new ArrayList<ModelRequest>();
        ModelClient model = r -> {
            sent.add(r);
            return r.turn() == 1 ? use("read_title") : new Decision.Finish("done");
        };
        for (var harness : List.of(assistant(model), assistant(model, PROPOSALS))) {
            for (var change : List.<Consumer<Message>>of(m -> m.readable = false, m -> m.sendable = false,
                    m -> m.selected = "other", m -> m.version++)) {
                sent.clear();
                var message = new Message("draft", true);
                message.afterRead = () -> change.accept(message);
                try (var session = harness.open(message)) {
                    var result = session.run("read");
                    assertEquals(DENIED, result.status());
                    assertEquals(Observation.Status.SUCCESS, result.observations().get(0).status());
                    assertEquals(1, sent.size());
                    assertEquals(Set.of("read_title"), visible(sent.get(0)));
                }
            }
            sent.clear();
            var denied = new Message("draft", true);
            denied.readable = false;
            try (var session = harness.open(denied)) {
                var result = session.run("read");
                assertTrue(visible(sent.get(0)).isEmpty());
                assertEquals(Observation.Status.DENIED, result.observations().get(0).status());
                assertFalse(denied.read);
                assertTrue(denied.updates.isEmpty());
            }
        }
    }

    @Test void aSharedDefinitionIsolatesReadOnlySessionsAndRechecksPendingProposals() {
        var harness = assistant(r -> {
            if (r.turn() == 1) {
                assertEquals(Set.of("read_title", "search"), visible(r));
                assertTrue(r.observations().isEmpty());
                return use("read_title");
            }
            var title = r.observations().get(0).text();
            if (title.equals("title/one/1")) {
                assertEquals(Set.of("propose"), visible(r));
                return use("propose");
            }
            assertEquals("title/two/1", title);
            assertTrue(visible(r).isEmpty());
            return new Decision.Finish(title);
        }, PROPOSALS, SEARCH);
        for (var change : List.<Consumer<Message>>of(m -> m.version++, m -> m.writable = false, m -> {})) {
            var author = new Message("one", true);
            var reader = new Message("two", false);
            try (var writable = harness.open(author); var readOnly = harness.open(reader)) {
                var pending = writable.run("revise");
                var answer = readOnly.run("read");
                assertEquals(NEEDS_INPUT, pending.status());
                assertEquals(2, pending.trace().size());
                assertEquals("pending/one/1", pending.pauseReference().orElseThrow());
                assertEquals(COMPLETED, answer.status());
                assertTrue(answer.pauseReference().isEmpty());
                assertNull(reader.pending);
                assertEquals(List.of("read/one/1"), author.updates);
                assertEquals(List.of("read/two/1"), reader.updates);
                change.accept(author);
                boolean valid = author.version == 1 && author.writable;
                assertEquals(valid, author.confirm(pending.pauseReference().orElseThrow()));
                assertEquals(valid ? 1 : 0, author.writes);
            }
        }
    }

    @Test void reviewSeesOnlyTheCandidateEvenWhenTheSessionAlsoCachesPrivateNotes() {
        var keys = Set.of("candidate", "notes");
        var author = new Role("author", "", Set.of(), keys, keys);
        var reviewer = new Role("reviewer", "", Set.of(), Set.of("candidate"), Set.of());
        WorkspaceModule handoff = w -> w.resource("handoff", c -> {
            var cache = Map.of("note", "private-cache");
            c.contribute(v -> {
                if (v.role().equals(author)) v.fact("annotation", cache.get("note"));
            });
            c.data((visible, role, task) -> {
                if (role.equals(author)) {
                    return List.of(ContextAssembler.Block.data("note", cache.get("note"), 1, true));
                }
                assertEquals(Map.of("candidate", "published"), visible.artifacts());
                return List.of(ContextAssembler.Block.data("summary", "approved excerpt", 1, true));
            });
            c.data(ContextAssembler.artifact("candidate", 1, false));
        });
        var remaining = new ArrayList<Integer>();
        var result = Harness.builder().workspace(Workspace.builder().install(handoff).build()).options(OPTIONS)
                .runtime((task, tools) -> List.of(new HarnessRuntime.Stage(author, task),
                        new HarnessRuntime.Stage(reviewer, "review", (r, finish) -> false)))
                .requestBudgetForTurn(4096, 0, (request, budget) -> {
                    remaining.add(budget.remainingTurns());
                    return request.context().cost();
                })
                .model(r -> {
                    if (r.context().roleId().equals("author")) {
                        assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("private-cache")));
                        return new Decision.Finish("ready", Map.of("candidate", "published", "notes", "private-note"));
                    }
                    assertFalse(r.toString().contains("private-"));
                    assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("published")));
                    assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("approved excerpt")));
                    return new Decision.Finish("deliver").withValue("unaccepted");
                }).build().run("draft");
        assertEquals(List.of(2, 1), remaining);
        assertEquals(REJECTED, result.status());
        assertTrue(result.value(String.class).isEmpty());
    }

    @Test void optionalToolsManageOnlyTheirOwnSwitchesAndSearchLeavesOnlyAnAnswer() {
        for (var message : List.of(new Message(null, false), new Message("draft", true))) {
            var harness = assistant(r -> {
                if (r.turn() == 1) {
                    assertEquals(message.target.isEmpty() ? Set.of("search") : Set.of("search", "read_title"), visible(r));
                    return use("search");
                }
                assertTrue(visible(r).isEmpty());
                return new Decision.Finish(r.observations().get(0).text());
            }, SEARCH, PROPOSALS);
            try (var session = harness.open(message)) {
                assertEquals("results", session.run("search").message());
                assertFalse(message.read);
            }
        }
    }
}
