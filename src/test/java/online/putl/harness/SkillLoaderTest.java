package online.putl.harness;

import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.agent.Skill;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class SkillLoaderTest {
    private static final AgentDefinition REVIEW = new AgentDefinition("review", "Review the article");
    private static final Skill CHECK = Skill.from(SkillLoaderTest.class, "fact-check");
    private static final Skill STYLE = new Skill("style", "Style guide", "Keep the author's voice", Set.of());
    private static final Tool<Void> SEARCH = Tool.of(spec("search", "Search"), i -> true, i -> "ok");

    private static Harness.Builder review(Skill skill) {
        return Harness.builder().agent(REVIEW).workspace(Workspace.builder()
                .install(Workspace.skillLoader()).skill(skill).build());
    }

    private static Tool.Call load(String id, String name) {
        return new Tool.Call(id, "load_skill", Map.of("name", name));
    }

    private static List<String> texts(TurnRequest request, String prefix) {
        return request.messages().stream().filter(b -> b.source().startsWith(prefix))
                .map(ContextAssembler.Block::text).toList();
    }

    @Test void catalogIsScopedToActualToolsAndActivationIsVisibleOnlyOnFollowingTurns() {
        var workspace = Workspace.builder().install(Workspace.skillLoader()).skill(CHECK).skill(STYLE)
                .resource("late", c -> { if (c.input(Boolean.class)) c.tool(SEARCH); }).build();
        var budgets = new ArrayList<Integer>();
        var requests = new ArrayList<TurnRequest>();
        var harness = Harness.builder().agent(REVIEW).workspace(workspace).maxTurns(3).maxToolCalls(2)
                .requestBudgetForTurn(8192, 0, (r, b) -> {
                    budgets.add(b.remainingToolCalls());
                    return r.context().cost();
                }).decisions(r -> {
                    requests.add(r);
                    return r.turn() < 3 ? new Decision.Use(load("call" + r.turn(), "fact-check"))
                            : new Decision.Finish("done");
                }).build();
        try (var full = harness.conversation(true); var limited = harness.conversation(false)) {
            var result = full.prompt(new TaskRequest("check")).skills("style").result();
            assertEquals(COMPLETED, result.status());
            assertEquals(2, result.observations().size());
            assertTrue(result.observations().stream().allMatch(o -> o.status() == Observation.Status.SUCCESS));
            assertFalse(result.toString().contains(CHECK.instructions()));
            assertEquals(List.of(2, 1, 0), budgets);
            assertEquals(List.of("fact-check: " + CHECK.description(), "style: " + STYLE.description()),
                    texts(requests.get(0), "agent/catalog/"));
            assertEquals(List.of(STYLE.instructions()), texts(requests.get(0), "@rule/agent/skill/"));
            for (var r : requests.subList(1, 3)) {
                assertEquals(List.of(CHECK.instructions(), STYLE.instructions()), texts(r, "@rule/agent/skill/"));
                assertEquals(2, r.tools().size());
            }
            assertEquals(COMPLETED, full.prompt("again").result().status());
            assertTrue(texts(requests.get(3), "@rule/agent/skill/").isEmpty());
            assertTrue(limited.prompt("limited").result().observations().stream()
                    .allMatch(o -> o.status() == Observation.Status.DENIED));
            for (var r : requests.subList(6, 9)) {
                assertEquals(List.of("style: " + STYLE.description()), texts(r, "agent/catalog/"));
                assertTrue(texts(r, "@rule/agent/skill/").isEmpty());
            }
        }
    }

    @Test void missingDependenciesHideLoaderAndMissingDeclarationsOrNameCollisionsFailAtOpen() {
        var result = review(CHECK).decisions(r -> {
            assertTrue(r.tools().isEmpty());
            assertTrue(texts(r, "agent/catalog/").isEmpty());
            return new Decision.Finish("done");
        }).build().run("check").result();
        assertEquals(COMPLETED, result.status());
        var empty = Workspace.builder().install(Workspace.skillLoader()).build();
        var invalid = Harness.builder().agent(REVIEW).workspace(empty).decisions(r -> fail()).build();
        assertThrows(IllegalStateException.class, invalid::conversation);
        var sameName = Tool.of(spec("load_skill", "Existing tool"), i -> true, i -> "old");
        var duplicate = review(STYLE).tool(sameName).decisions(r -> fail()).build();
        assertThrows(IllegalStateException.class, duplicate::conversation);
        var legacy = Harness.builder().tool(sameName).decisions(r -> r.turn() == 1
                ? useTool("old", "load_skill")
                : new Decision.Finish(r.observations().get(0).text())).build();
        assertEquals("old", legacy.run("check").result().message());
    }

    @Test void invalidCallsCannotChangeTheCatalogOrExposeSkillText() {
        var result = review(STYLE).maxTurns(4).decisions(r -> {
            assertFalse(r.toString().contains(STYLE.instructions()));
            return switch (r.turn()) {
                case 1 -> new Decision.Use(load("1", "../style"));
                case 2 -> useTool("2", "load_skill", Map.of("path", "style"));
                case 3 -> new Decision.Use(load("3", "other"));
                default -> new Decision.Finish("ok");
            };
        }).build().run("check").result();
        assertEquals(List.of(Observation.Status.DENIED, Observation.Status.INVALID_ARGUMENTS,
                Observation.Status.DENIED), result.observations().stream().map(Observation::status).toList());
    }

    @Test void loaderIsAnOrdinarySingleToolAndNeverGrantsAnExtraDecision() {
        var batch = Decision.batch(load("1", "style"), new Tool.Call("2", "search", Map.of()));
        var calls = new AtomicInteger();
        var b = review(STYLE).tool(SEARCH).maxCallsPerTurn(2).maxTurns(3)
                .decisions(r -> { calls.incrementAndGet(); return batch; });
        var mixed = b.build().run("check").result();
        assertEquals(REJECTED, mixed.status());
        assertTrue(mixed.observations().isEmpty());
        assertEquals(TOOL_LIMIT, b.maxToolCalls(1).build().run("check").result().status());
        assertEquals(2, calls.get());
        var repeated = review(STYLE).maxTurns(2).decisions(r -> new Decision.Use(load("1", "style")));
        assertEquals(DUPLICATE_CALL, repeated.build().run("check").result().status());
        var last = repeated.maxTurns(1).build().run("check").result();
        assertEquals(TURN_LIMIT, last.status());
        assertEquals(Observation.Status.SUCCESS, last.observations().get(0).status());
    }

    @Test void catalogAndActivatedInstructionsAreBothRequiredByTheContextBudget() {
        var large = "x".repeat(2048);
        var catalog = new Skill("large", large, "body", Set.of());
        assertEquals(CONTEXT_LIMIT, review(catalog).contextBudget(1024).decisions(r -> fail()).build().run("x").result().status());
        var body = new Skill("large", "summary", large, Set.of());
        var result = review(body).contextBudget(1024)
                .decisions(r -> new Decision.Use(load("1", "large"))).build().run("x").result();
        assertEquals(CONTEXT_LIMIT, result.status());
        assertEquals(1, result.trace().size());
        assertEquals(Observation.Status.SUCCESS, result.observations().get(0).status());
    }

    @Test void oneSkillUsesEachWorkspacesOwnToolAndStaysActiveAfterSearchIsDisabled() {
        var first = searchWorkspace("public", true);
        var other = searchWorkspace("private", true);
        assertEquals("public", first.run("check").result().message());
        assertEquals("private", other.run("check").result().message());
        assertEquals("public", first.run("check again").result().message());

        var denied = searchWorkspace("restricted", false).run("check").result();
        assertEquals(DENIED, denied.status());
        assertEquals(2, denied.trace().size());
    }

    private static Harness searchWorkspace(String source, boolean canSend) {
        var workspace = Workspace.builder().skill(CHECK).install(Workspace.skillLoader())
                .resource("scoped-search", ctx -> {
                    var searched = new AtomicBoolean();
                    ctx.tool(Tool.of(SEARCH.spec(), i -> !searched.get(), i -> {
                        searched.set(true);
                        return source;
                    }));
                    ctx.contribute(view -> { if (searched.get()) view.disable("search"); });
                    ctx.authorizingRequests(request -> !searched.get() || canSend);
                })
                .install(w -> w.resource("later", ctx -> ctx.authorizingRequests(request -> true)))
                .build();
        return Harness.builder().agent(REVIEW).workspace(workspace).maxTurns(3).decisions(r -> {
            if (r.turn() == 1) return new Decision.Use(load("1", "fact-check"));
            assertEquals(List.of(CHECK.instructions()), texts(r, "@rule/agent/skill/"));
            if (r.turn() == 2) return useTool("2", "search");
            assertTrue(r.tools().stream().noneMatch(t -> t.name().equals("search")));
            return new Decision.Finish(r.observations().get(1).text());
        }).build();
    }
}
