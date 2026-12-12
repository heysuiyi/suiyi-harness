package online.putl.harness;

import org.junit.jupiter.api.Test;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static online.putl.harness.ContextAssembler.artifact;
import static org.junit.jupiter.api.Assertions.*;

class AgentRuntimeTest {
    final Workspace space = new Workspace("写一篇缓存指南", "保留出处", Map.of("private", "内部笔记"));
    final Role editor = new Role("editor", "规划章节", Set.of("outline"), Set.of("outline"));
    final Role writer = new Role("writer", "按大纲写作", Set.of("outline", "draft", "review"), Set.of("draft"));
    final Role reviewer = new Role("reviewer", "检查准确性", Set.of("draft", "review"), Set.of("review"));

    AgentRuntime runtime(Workspace workspace, String input) {
        return new AgentRuntime(workspace, new ContextAssembler(1000, b -> b.text().length(),
                List.of(artifact(input, 1, true), artifact("private", 2, false))));
    }

    @Test void handoffAcrossRolesAndRestore() {
        var planning = new AgentRuntime(space, new ContextAssembler(1000, b -> b.text().length(), List.of()));
        planning.run(editor, "列大纲", ctx -> Map.of("outline", "缓存失效"));
        runtime(space, "outline").run(writer, "写初稿", ctx -> {
            assertEquals("缓存失效", ctx.blocks().get(4).text());
            return Map.of("draft", "设置过期时间");
        });
        var restored = new Workspace(space.snapshot());
        runtime(restored, "draft").run(reviewer, "审稿", ctx -> {
            assertEquals("设置过期时间", ctx.blocks().get(4).text());
            assertEquals(5, ctx.blocks().size());
            return Map.of("review", "补充随机抖动");
        });
        var revision = new AgentRuntime(restored, new ContextAssembler(1000, b -> b.text().length(),
                List.of(artifact("draft", 1, true), artifact("review", 2, true))));
        var result = revision.run(writer, "修订", ctx -> {
            assertEquals("补充随机抖动", ctx.blocks().get(4).text());
            return Map.of("draft", ctx.blocks().get(5).text() + "并引入随机抖动");
        });
        assertEquals(4, result.committedVersion());
        assertEquals("设置过期时间并引入随机抖动", restored.snapshot().artifacts().get("draft"));
    }

    @Test void deniedWriteIsAtomic() {
        var rt = new AgentRuntime(space, new ContextAssembler(10, b -> 1, List.of()));
        assertThrows(SecurityException.class, () -> rt.run(reviewer, "检查",
                ctx -> Map.of("draft", "覆盖", "review", "通过")));
        assertEquals(0, space.snapshot().version());
        assertFalse(space.snapshot().artifacts().containsKey("review"));
    }

    @Test void staleTurnCannotOverwriteNewerWork() {
        var rt = new AgentRuntime(space, new ContextAssembler(10, b -> 1, List.of()));
        assertThrows(ConcurrentModificationException.class, () -> rt.run(writer, "更新", ctx -> {
            rt.run(writer, "插入修改", other -> Map.of("draft", "新版"));
            return Map.of("draft", "旧版");
        }));
        assertEquals("新版", space.snapshot().artifacts().get("draft"));
    }

    @Test void visibilityAndBudget() {
        var rt = new AgentRuntime(space, new ContextAssembler(6, b -> 1, List.of((view, role, task) -> {
            assertTrue(view.artifacts().isEmpty());
            return List.of(ContextAssembler.Block.data("low", "历史", 0, false),
                    ContextAssembler.Block.data("high", "最近反馈", 9, false),
                    ContextAssembler.Block.data("required", "当前版本", -1, true));
        })));
        var ctx = rt.prepare(writer, "写作");
        assertEquals(List.of("low"), ctx.omitted());
        assertEquals("required", ctx.blocks().get(4).source());
        assertEquals("high", ctx.blocks().get(5).source());
    }

    @Test void missingOrOversizedInputsStopBeforeInvocation() {
        assertThrows(IllegalStateException.class, () -> runtime(space, "private").run(writer, "写作", ctx -> fail()));
        var rt = new AgentRuntime(space, new ContextAssembler(3, b -> 1, List.of()));
        assertThrows(IllegalStateException.class, () -> rt.run(writer, "写作", ctx -> fail()));
    }
}
