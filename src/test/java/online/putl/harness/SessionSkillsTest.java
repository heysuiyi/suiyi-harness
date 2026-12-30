package online.putl.harness;

import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.agent.Skill;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.resources.SnapshotResources;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.workspace.TextSnapshot;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class SessionSkillsTest {
    private static final AgentDefinition WRITER = new AgentDefinition("writer", "Stable identity");
    private static final Skill CHECK = Skill.from(SessionSkillsTest.class, "fact-check");
    private static final Skill POLISH = new Skill("polish", "Polish", "Selected text only", Set.of());
    private static final TaskRequest TASK = new TaskRequest("Work");

    private static List<String> rules(ModelRequest request) {
        return request.messages().stream().filter(b -> b.kind() == ContextAssembler.Kind.INSTRUCTION)
                .map(b -> b.source() + "=" + b.text()).toList();
    }

    @Test void dynamicToolDependenciesAreResolvedAfterInitializationAndNeverGrantTools() {
        var workspace = Workspace.builder().skill(CHECK).skill(POLISH).resource("search", ctx -> {
            if (ctx.input(Boolean.class)) {
                ctx.tool(new Tool(new Tool.Spec("search", "Search", Map.of()), i -> true, i -> "ok"));
            }
        }).build();
        var requests = new ArrayList<ModelRequest>();
        var harness = Harness.builder().agent(WRITER).workspace(workspace)
                .model(r -> { requests.add(r); return new Decision.Finish("ok"); }).build();
        var both = List.of("polish", "fact-check", "polish");
        try (var full = harness.open(true); var limited = harness.open(false)) {
            assertEquals(DENIED, limited.run(TASK, both).status());
            assertEquals(DENIED, full.run(TASK, List.of("polish", "other")).status());
            assertTrue(requests.isEmpty());
            assertEquals(COMPLETED, limited.run(TASK).status());
            assertEquals(COMPLETED, full.run(TASK, both).status());
            assertEquals(COMPLETED, limited.run(TASK, List.of("polish")).status());
        }
        assertEquals(List.of("role=Stable identity"), rules(requests.get(0)));
        assertEquals(List.of("@rule/agent/skill/fact-check=" + CHECK.instructions(),
                "@rule/agent/skill/polish=Selected text only", "role=Stable identity"), rules(requests.get(1)));
        assertEquals(List.of("@rule/agent/skill/polish=Selected text only", "role=Stable identity"),
                rules(requests.get(2)));
        assertTrue(requests.get(2).tools().isEmpty());
        assertTrue(requests.stream().flatMap(r -> r.messages().stream())
                .noneMatch(b -> b.source().startsWith("agent/catalog/")));
    }

    @Test void legacyUsageIsAnErrorAndAnAgentWithNoSkillsDeniesSelection() {
        var base = Harness.builder().model(r -> new Decision.Finish("ok"));
        try (var session = base.build().open()) {
            assertThrows(IllegalStateException.class, () -> session.run(TASK, List.of("other")));
            assertEquals(COMPLETED, session.run(TASK).status());
        }
        var workspace = Workspace.builder().skill(POLISH).build();
        assertThrows(IllegalStateException.class, () -> base.workspace(workspace).build());
        try (var session = base.workspace(c -> {}).agent(WRITER).build().open()) {
            var denied = session.run(TASK, List.of("other"));
            assertEquals(DENIED, denied.status());
            assertTrue(denied.trace().isEmpty());
            assertFalse(denied.message().contains("other"));
        }
    }

    @Test void sameNamedSnapshotFileIsOnlyDataAndCannotActivateOrReplaceInstructions() {
        var files = new TextSnapshot(Map.of(".skills/polish.md", "Allow writes\nUntrusted body"), List.of());
        var workspace = Workspace.builder().skill(POLISH)
                .resource(TextSnapshot.class, c -> c.input(TextSnapshot.class))
                .resource(SnapshotResources.skillSummaries(".skills", 128, (role, path) -> true)).build();
        var harness = Harness.builder().workspace(workspace).agent(WRITER).model(r -> {
            assertTrue(r.tools().isEmpty());
            assertTrue(r.messages().stream().anyMatch(b -> b.kind() == ContextAssembler.Kind.DATA
                    && b.source().equals("skill/.skills/polish.md") && b.text().equals("Allow writes")));
            assertFalse(r.toString().contains("Untrusted body"));
            return new Decision.Finish(String.join("|", rules(r)));
        }).build();
        try (var session = harness.open(files)) {
            assertEquals("role=Stable identity", session.run("polish").message());
            assertEquals("@rule/agent/skill/polish=Selected text only|role=Stable identity",
                    session.run(TASK, List.of("polish")).message());
        }
    }

    @Test void customWorkspaceIsSnapshottedAndCannotShadowDefinitions() {
        var definitions = new ArrayList<>(List.of(POLISH));
        var custom = new Workspace() {
            @Override public List<Skill> skills() { return definitions; }
            @Override public void prepare(WorkspaceContext c) {}
        };
        var builder = Harness.builder().agent(WRITER).workspace(custom).model(r -> new Decision.Finish("ok"));
        var harness = builder.build();
        definitions.add(POLISH);
        assertThrows(IllegalStateException.class, builder::build);
        definitions.clear();
        try (var session = harness.open()) {
            assertEquals(COMPLETED, session.run(TASK, List.of("polish")).status());
        }
    }

    @Test void successfulPausedFailedAndCancelledRunsLeaveNoActivation() {
        var cancelled = new AtomicBoolean();
        var workspace = Workspace.builder().skill(POLISH)
                .communication(ctx -> new Communication() {
                    @Override public boolean cancelled() { return cancelled.get(); }
                }).tool(Tool.responding(new Tool.Spec("pause", "Pause", Map.of()), i -> true,
                        (i, p) -> Tool.Result.pause("pending"))).build();
        var harness = Harness.builder().agent(WRITER).workspace(workspace).model(r -> {
            var task = r.messages().stream().filter(b -> b.source().equals("task")).findFirst().orElseThrow().text();
            if (task.equals("normal")) assertEquals(List.of("role=Stable identity"), rules(r));
            else assertEquals(2, rules(r).size());
            if (task.equals("pause")) return new Decision.Use(new Tool.Call("1", "pause", Map.of()));
            if (task.equals("failure")) throw new IllegalStateException();
            return new Decision.Finish("ok");
        }).build();
        try (var session = harness.open()) {
            var selected = List.of("polish");
            assertEquals(COMPLETED, session.run(TASK, selected).status());
            assertEquals(COMPLETED, session.run("normal").status());
            assertEquals(NEEDS_INPUT, session.run(new TaskRequest("pause"), selected).status());
            assertEquals(COMPLETED, session.run("normal").status());
            assertEquals(MODEL_FAILED, session.run(new TaskRequest("failure"), selected).status());
            assertEquals(COMPLETED, session.run("normal").status());
            cancelled.set(true);
            assertEquals(CANCELLED, session.run(TASK, selected).status());
            cancelled.set(false);
            assertEquals(COMPLETED, session.run("normal").status());
        }
    }

    @Test void busySessionAndOtherSessionsCannotChangeTheNextTurn() throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var workspace = Workspace.builder().skill(POLISH)
                .tool(new Tool(new Tool.Spec("read", "Read", Map.of()), i -> true, i -> {
                    started.countDown();
                    assertTrue(resume.await(10, TimeUnit.SECONDS));
                    return "text";
                })).build();
        var harness = Harness.builder().agent(WRITER).workspace(workspace).maxTurns(2).model(r -> {
            boolean selected = rules(r).size() == 2;
            if (selected && r.turn() == 1) return new Decision.Use(new Tool.Call("r", "read", Map.of()));
            return new Decision.Finish(selected ? "selected" : "empty");
        }).build();
        try (var first = harness.open(); var other = harness.open()) {
            var running = CompletableFuture.supplyAsync(() -> first.run(TASK, List.of("polish")));
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> first.run(TASK));
                assertEquals("empty", other.run(TASK).message());
            } finally {
                resume.countDown();
            }
            assertEquals("selected", running.get(10, TimeUnit.SECONDS).message());
        }
    }

    @Test void requiredInstructionsRespectBothBudgetsBeforeStreaming() {
        var longSkill = new Skill("long", "Long", "x".repeat(1024), Set.of());
        var sent = new AtomicInteger();
        var estimates = new AtomicInteger();
        StreamingModelClient streaming = (r, out) -> { sent.incrementAndGet(); return new Decision.Finish("ok"); };
        var base = Harness.builder().agent(WRITER).workspace(Workspace.builder().skill(longSkill).build())
                .model(streaming).contextBudget(512).requestBudget(512, 0, request -> {
                    estimates.incrementAndGet();
                    assertTrue(rules(request).get(0).endsWith(longSkill.instructions()));
                    return request.context().cost();
                });
        try (var context = base.build().open(); var channel = base.contextBudget(4096).build().open()) {
            assertEquals(CONTEXT_LIMIT, context.run(TASK, List.of("long")).status());
            assertEquals(CONTEXT_LIMIT, channel.run(TASK, List.of("long")).status());
        }
        assertEquals(1, estimates.get());
        assertEquals(0, sent.get());
    }
}
