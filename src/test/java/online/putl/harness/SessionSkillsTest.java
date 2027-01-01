package online.putl.harness;

import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.agent.Skill;
import online.putl.harness.client.*;
import online.putl.harness.resources.SnapshotResources;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.workspace.TextSnapshot;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class SessionSkillsTest {
    private static final AgentDefinition WRITER = new AgentDefinition("writer", "Stable identity");
    private static final Skill CHECK = Skill.from(SessionSkillsTest.class, "fact-check");
    private static final Skill POLISH = new Skill("polish", "Polish", "Selected text only", Set.of());
    private static final TaskRequest TASK = new TaskRequest("Work");

    private static List<String> rules(TurnRequest request) {
        return request.messages().stream().filter(b -> b.kind() == ContextAssembler.Kind.INSTRUCTION)
                .map(b -> b.source() + "=" + b.text()).toList();
    }

    @Test void dynamicToolDependenciesAreResolvedAfterInitializationAndNeverGrantTools() {
        var workspace = Workspace.builder().skill(CHECK).skill(POLISH).resource("search", ctx -> {
            if (ctx.input(Boolean.class)) {
                ctx.tool(Tool.of(spec("search", "Search"), i -> true, i -> "ok"));
            }
        }).build();
        var requests = new ArrayList<TurnRequest>();
        var harness = Harness.builder().agent(WRITER).workspace(workspace)
                .decisions(r -> { requests.add(r); return new Decision.Finish("ok"); }).build();
        var both = List.of("polish", "fact-check", "polish");
        try (var full = harness.conversation(true); var limited = harness.conversation(false)) {
            assertEquals(DENIED, limited.prompt(TASK).skills(both.toArray(String[]::new)).result().status());
            assertEquals(DENIED, full.prompt(TASK).skills("polish", "other").result().status());
            assertTrue(requests.isEmpty());
            assertEquals(COMPLETED, limited.prompt(TASK).result().status());
            assertEquals(COMPLETED, full.prompt(TASK).skills(both.toArray(String[]::new)).result().status());
            assertEquals(COMPLETED, limited.prompt(TASK).skills("polish").result().status());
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
        var base = Harness.builder().decisions(r -> new Decision.Finish("ok"));
        try (var session = base.build().conversation()) {
            assertThrows(IllegalStateException.class, () -> session.prompt(TASK).skills("other").result());
            assertEquals(COMPLETED, session.prompt(TASK).result().status());
        }
        var workspace = Workspace.builder().skill(POLISH).build();
        assertThrows(IllegalStateException.class, () -> base.workspace(workspace).build());
        try (var session = base.workspace(c -> {}).agent(WRITER).build().conversation()) {
            var denied = session.prompt(TASK).skills("other").result();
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
        var harness = Harness.builder().workspace(workspace).agent(WRITER).decisions(r -> {
            assertTrue(r.tools().isEmpty());
            assertTrue(r.messages().stream().anyMatch(b -> b.kind() == ContextAssembler.Kind.DATA
                    && b.source().equals("skill/.skills/polish.md") && b.text().equals("Allow writes")));
            assertFalse(r.toString().contains("Untrusted body"));
            return new Decision.Finish(String.join("|", rules(r)));
        }).build();
        try (var session = harness.conversation(files)) {
            assertEquals("role=Stable identity", session.prompt("polish").result().message());
            assertEquals("@rule/agent/skill/polish=Selected text only|role=Stable identity",
                    session.prompt(TASK).skills("polish").result().message());
        }
    }

    @Test void customWorkspaceIsSnapshottedAndCannotShadowDefinitions() {
        var definitions = new ArrayList<>(List.of(POLISH));
        var custom = new Workspace() {
            @Override public List<Skill> skills() { return definitions; }
            @Override public void prepare(WorkspaceContext c) {}
        };
        var builder = Harness.builder().agent(WRITER).workspace(custom).decisions(r -> new Decision.Finish("ok"));
        var harness = builder.build();
        definitions.add(POLISH);
        assertThrows(IllegalStateException.class, builder::build);
        definitions.clear();
        try (var session = harness.conversation()) {
            assertEquals(COMPLETED, session.prompt(TASK).skills("polish").result().status());
        }
    }

    @Test void successfulPausedFailedAndCancelledRunsLeaveNoActivation() {
        var cancelled = new AtomicBoolean();
        var workspace = Workspace.builder().skill(POLISH)
                .communication(ctx -> new Communication() {
                    @Override public boolean cancelled() { return cancelled.get(); }
                }).tool(Tool.of(spec("pause", "Pause"), i -> true,
                        (i, p) -> Tool.Result.pause("pending"))).build();
        var harness = Harness.builder().agent(WRITER).workspace(workspace).decisions(r -> {
            var task = r.messages().stream().filter(b -> b.source().equals("task")).findFirst().orElseThrow().text();
            if (task.equals("normal")) assertEquals(List.of("role=Stable identity"), rules(r));
            else assertEquals(2, rules(r).size());
            if (task.equals("pause")) return useTool("1", "pause");
            if (task.equals("failure")) throw new IllegalStateException();
            return new Decision.Finish("ok");
        }).build();
        try (var session = harness.conversation()) {
            var selected = List.of("polish");
            assertEquals(COMPLETED, session.prompt(TASK).skills(selected.toArray(String[]::new)).result().status());
            assertEquals(COMPLETED, session.prompt("normal").result().status());
            assertEquals(NEEDS_INPUT, session.prompt(new TaskRequest("pause")).skills(selected.toArray(String[]::new)).result().status());
            assertEquals(COMPLETED, session.prompt("normal").result().status());
            assertEquals(MODEL_FAILED, session.prompt(new TaskRequest("failure")).skills(selected.toArray(String[]::new)).result().status());
            assertEquals(COMPLETED, session.prompt("normal").result().status());
            cancelled.set(true);
            assertEquals(CANCELLED, session.prompt(TASK).skills(selected.toArray(String[]::new)).result().status());
            cancelled.set(false);
            assertEquals(COMPLETED, session.prompt("normal").result().status());
        }
    }

    @Test void busySessionAndOtherSessionsCannotChangeTheNextTurn() throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var workspace = Workspace.builder().skill(POLISH)
                .tool(Tool.of(spec("read", "Read"), i -> true, i -> {
                    started.countDown();
                    assertTrue(resume.await(10, TimeUnit.SECONDS));
                    return "text";
                })).build();
        var harness = Harness.builder().agent(WRITER).workspace(workspace).maxTurns(2).decisions(r -> {
            boolean selected = rules(r).size() == 2;
            if (selected && r.turn() == 1) return useTool("r", "read");
            return new Decision.Finish(selected ? "selected" : "empty");
        }).build();
        try (var first = harness.conversation(); var other = harness.conversation()) {
            var running = CompletableFuture.supplyAsync(() -> first.prompt(TASK).skills("polish").result());
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> first.prompt(TASK).result());
                assertEquals("empty", other.prompt(TASK).result().message());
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
        StreamingDecisionSource streaming = (r, out) -> { sent.incrementAndGet(); return new Decision.Finish("ok"); };
        var base = Harness.builder().agent(WRITER).workspace(Workspace.builder().skill(longSkill).build())
                .decisions(streaming).contextBudget(512).requestBudget(512, 0, request -> {
                    estimates.incrementAndGet();
                    assertTrue(rules(request).get(0).endsWith(longSkill.instructions()));
                    return request.context().cost();
                });
        try (var context = base.build().conversation(); var channel = base.contextBudget(4096).build().conversation()) {
            assertEquals(CONTEXT_LIMIT, context.prompt(TASK).skills("long").result().status());
            assertEquals(CONTEXT_LIMIT, channel.prompt(TASK).skills("long").result().status());
        }
        assertEquals(1, estimates.get());
        assertEquals(0, sent.get());
    }
}
