package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ArtifactStoreTest {
    private final ArtifactStore store = new ArtifactStore(Map.of("private", "hidden"));
    private final Role author = new Role("author", "write", Set.of(), Set.of("draft"), Set.of("draft"));
    private final Role editor = new Role("editor", "review", Set.of(), Set.of("draft", "review"), Set.of("review"));

    @Test void handoffFiltersByRoleAndKeepsSnapshotsImmutable() {
        store.commit(0, author, Map.of("draft", "v1"));
        var before = store.view(editor);
        assertEquals(Map.of("draft", "v1"), before.artifacts());
        assertThrows(UnsupportedOperationException.class, () -> before.artifacts().put("draft", "other"));
        store.commit(1, editor, Map.of("review", "ok"));
        assertEquals(2, store.snapshot().version());
        assertFalse(store.view(author).artifacts().containsKey("review"));
        assertEquals(Map.of("draft", "v1"), before.artifacts());
    }

    @Test void rejectedAndStaleWritesCannotPartiallyCommit() {
        var before = store.snapshot();
        assertThrows(SecurityException.class,
                () -> store.commit(0, editor, Map.of("draft", "override", "review", "ok")));
        assertEquals(before, store.snapshot());
        store.commit(0, author, Map.of("draft", "latest"));
        assertThrows(ConcurrentModificationException.class, () -> store.commit(0, author, Map.of("draft", "stale")));
        assertEquals("latest", store.snapshot().artifacts().get("draft"));
    }

    @Test void changeDuringAssemblyStopsBeforeTheModelReceivesStaleInput() {
        store.commit(0, author, Map.of("draft", "v1"));
        var inputs = new ContextAssembler(20, block -> 1, List.of(
                ContextAssembler.checkedArtifact("draft", "v1"::equals),
                (view, role, task) -> {
                    store.commit(1, author, Map.of("draft", "v2"));
                    return List.of();
                }));
        var result = new LoopFixture(store, inputs).loop(editor, Environment.empty(), new ToolRegistry(List.of()),
                request -> fail()).run("review", 1).result();
        assertEquals(CONFLICT, result.status());
        assertTrue(result.trace().isEmpty());
    }

    @Test void selectedMaterialRespectsVisibilityPriorityAndBudget() {
        var inputs = new ContextAssembler(5, block -> 1, List.of((view, role, task) -> {
            assertTrue(view.artifacts().isEmpty());
            return List.of(ContextAssembler.Block.data("low", "history", 0, false),
                    ContextAssembler.Block.data("high", "recent", 9, false),
                    ContextAssembler.Block.data("required", "version", -1, true));
        }));
        var result = new LoopFixture(store, inputs).loop(editor, Environment.empty(), new ToolRegistry(List.of()), r -> {
            assertEquals(List.of("low"), r.context().omitted());
            assertEquals(List.of("role", "task", "@turn", "required", "high"),
                    r.messages().stream().map(ContextAssembler.Block::source).toList());
            return new Decision.Finish("ok");
        }).run("review", 1).result();
        assertEquals(COMPLETED, result.status());
    }
}
