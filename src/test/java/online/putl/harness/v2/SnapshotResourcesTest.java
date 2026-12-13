package online.putl.harness.v2;

import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.ContextAssembler.Kind;
import online.putl.harness.Role;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.SnapshotReader;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.workspace.TextSnapshot;
import online.putl.harness.v2.resources.SnapshotResources;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class SnapshotResourcesTest {
    private static final String ORDER = "order/api/Cost.java";
    private static final String TAX = "tax/Rate.java";
    private static final TextSnapshot FILES = new TextSnapshot(Map.of(
            "AGENTS.md", "root",
            "order/AGENTS.md", "order",
            "order/api/AGENTS.md", "api",
            "tax/AGENTS.md", "tax",
            ".skills/common.md", "common summary\nprivate body",
            "order/.skills/cost.md", "cost summary\nprivate body",
            "order/api/.skills/hidden.md", "confidential",
            "order/api/.skills/nested/skip.md", "not a direct child",
            ORDER, "order source", TAX, "tax source"), List.of("AGENTS.md"));

    private static final Workspace.Resource RULES = SnapshotResources.instructions("AGENTS.md", 128,
            (role, path) -> !role.id().equals("reviewer") || path.equals("AGENTS.md"));
    private static final Workspace.Resource SKILLS = SnapshotResources.skillSummaries(".skills", 128,
            (role, path) -> !path.endsWith("hidden.md") && !role.id().equals("reviewer"));

    private static Workspace workspace() {
        return Workspace.builder().resource(RULES).resource(SKILLS)
                .resource(TextSnapshot.class, c -> c.input(TextSnapshot.class))
                .resource("reader", c -> c.tool(SnapshotReader.tool("read", () -> c.get(TextSnapshot.class),
                        i -> !i.call().arguments().get("path").equals("blocked"), 4096)), TextSnapshot.class)
                .build();
    }

    private static Decision read(int turn, String path) {
        return new Decision.Use(new Tool.Call("read-" + turn, "read", Map.of("path", path, "version", "", "start", "0")));
    }

    private static List<String> materials(ModelRequest request) {
        return request.messages().stream().filter(b -> b.source().startsWith("@rule/") || b.source().startsWith("skill/"))
                .peek(b -> assertEquals(b.source().startsWith("skill/") ? Kind.DATA : Kind.INSTRUCTION, b.kind()))
                .map(Block::text).toList();
    }

    @Test void rootAncestorsAndOnlyTheActiveBranchContributeInOrder() {
        var root = List.of("root", "common summary");
        var order = List.of("root", "order", "api", "common summary", "cost summary");
        var harness = Harness.builder().workspace(workspace()).model(r -> {
            switch (r.turn()) {
                case 1 -> { assertEquals(root, materials(r)); return read(1, ORDER); }
                case 2 -> { assertEquals(order, materials(r)); return read(2, "blocked"); }
                case 3 -> {
                    assertEquals(Observation.Status.DENIED, r.observations().get(1).status());
                    assertEquals(order, materials(r));
                    return read(3, ORDER);
                }
                case 4 -> { assertEquals(order, materials(r)); return read(4, TAX); }
                default -> {
                    assertEquals(List.of("root", "tax", "common summary"), materials(r));
                    return new Decision.Finish("done");
                }
            }
        }).build();
        try (var session = harness.open(FILES)) {
            assertEquals(COMPLETED, session.run("check modules").status());
        }
    }

    @Test void actorAndSessionDoNotInheritTheOtherActorsActiveBranch() {
        var author = new AgentProfile(new Role("author", "check", Set.of(), Set.of()), Set.of("read"));
        var editor = new AgentProfile(new Role("editor", "check", Set.of(), Set.of()), Set.of());
        var reviewer = new AgentProfile(new Role("reviewer", "check", Set.of(), Set.of()), Set.of("read"));
        var harness = Harness.builder().workspace(workspace()).runtime(HarnessRuntime.sequence(author, editor, reviewer))
                .model(r -> {
                    if (r.context().roleId().equals("editor")) {
                        assertEquals(List.of("root", "common summary"), materials(r));
                        return new Decision.Finish("ok");
                    }
                    if (r.context().roleId().equals("reviewer")) {
                        assertEquals(List.of("root"), materials(r));
                    } else {
                        assertEquals(r.turn() == 2, materials(r).contains("order"));
                    }
                    return r.turn() == 1 ? read(1, ORDER) : new Decision.Finish("done");
                }).build();
        for (int i = 0; i < 2; i++) {
            try (var session = harness.open(FILES)) {
                assertEquals(COMPLETED, session.run("review").status());
            }
        }
    }

    @Test void unrelatedEvidenceCannotActivateRulesJustByUsingTheSameResourceName() {
        String version = FILES.readPage(ORDER, null, 0, 10).version();
        for (var span : List.of(new TextEvidence(ORDER, "other-version", "text", 0, 1, 0),
                new TextEvidence(ORDER, version, "summary", 0, 1, 0))) {
            Tool.Reader other = i -> new Observation.Output("x", List.of(span));
            var harness = Harness.builder().workspace(workspace())
                    .tool(new Tool(new Tool.Spec("other", "unrelated", Map.of()), i -> true, other)).model(r -> {
                        assertEquals(List.of("root", "common summary"), materials(r));
                        if (r.turn() == 1) return new Decision.Use(new Tool.Call("x", "other", Map.of()));
                        return new Decision.Finish("ok");
                    }).build();
            try (var session = harness.open(FILES)) {
                assertEquals(COMPLETED, session.run("check").status());
            }
        }
    }

    @Test void emptyAndMissingRulesAreOptionalButOversizedRulesAreNeverTruncated() {
        var calls = new AtomicInteger();
        var harness = Harness.builder().workspace(c -> {
            c.resource(TextSnapshot.class, c.input(TextSnapshot.class));
            c.resource(SnapshotResources.instructions("AGENTS.md", 4, (role, path) -> true));
        }).model(r -> {
            calls.incrementAndGet();
            assertTrue(materials(r).isEmpty());
            return new Decision.Finish("ok");
        }).build();
        for (String rule : List.of("", "    ", "12345")) {
            var files = new TextSnapshot(rule.isEmpty() ? Map.of() : Map.of("AGENTS.md", rule), List.of());
            try (var session = harness.open(files)) {
                assertEquals(rule.length() > 4 ? CONTEXT_LIMIT : COMPLETED, session.run("inspect").status());
            }
        }
        assertEquals(2, calls.get());
    }

    @Test void accessIsRecheckedAndSummaryLimitsRespectCodePointBoundaries() {
        var allowed = new AtomicBoolean(true);
        var snapshots = new TextSnapshot(Map.of("rules", "allowed", "catalog/a.md", "ab😀xyz\nprivate"), List.of());
        var workspace = Workspace.builder()
                .resource(TextSnapshot.class, c -> snapshots)
                .resource(SnapshotResources.instructions("rules", 32, (role, path) -> allowed.get()))
                .resource(SnapshotResources.skillSummaries("catalog", 3, (role, path) -> allowed.get())).build();
        var harness = Harness.builder().workspace(workspace).model(r -> {
            assertEquals(allowed.get() ? List.of("allowed", "ab") : List.of(), materials(r));
            return new Decision.Finish("ok");
        }).build();
        try (var session = harness.open()) {
            assertEquals(COMPLETED, session.run("before").status());
            allowed.set(false);
            assertEquals(COMPLETED, session.run("after").status());
        }
    }

    @Test void missingDependenciesAndInvalidConventionsFailBeforeTheFirstDecision() {
        var harness = Harness.builder().workspace(Workspace.builder().resource(SKILLS).build()).model(r -> fail()).build();
        assertTrue(assertThrows(IllegalStateException.class, harness::open).getMessage().contains("TextSnapshot"));
        assertThrows(IllegalArgumentException.class, () -> SnapshotResources.instructions("../rules", 128, (r, p) -> true));
        assertThrows(IllegalArgumentException.class, () -> SnapshotResources.skillSummaries("a/b", 32, (r, p) -> true));
    }
}
