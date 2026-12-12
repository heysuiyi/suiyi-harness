package online.putl.harness;

import org.junit.jupiter.api.Test;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static online.putl.harness.ContextAssembler.artifact;
import static org.junit.jupiter.api.Assertions.*;

class AgentRuntimeTest {
    final Workspace space = new Workspace("处理输入", "按权限提交", Map.of("private", "不可见数据"));
    final Role source = new Role("source", "提供输入", Set.of("input"), Set.of("input"));
    final Role processor = new Role("processor", "更新结果", Set.of("input", "result", "feedback"), Set.of("result"));
    final Role validator = new Role("validator", "返回反馈", Set.of("result", "feedback"), Set.of("feedback"));

    AgentRuntime runtime(Workspace workspace, String input) {
        return new AgentRuntime(workspace, new ContextAssembler(1000, b -> b.text().length(),
                List.of(artifact(input, 1, true), artifact("private", 2, false))));
    }

    @Test void handoffAcrossRolesAndRestore() {
        var initial = new AgentRuntime(space, new ContextAssembler(1000, b -> b.text().length(), List.of()));
        initial.run(source, "发布输入", ctx -> Map.of("input", "value"));
        runtime(space, "input").run(processor, "生成结果", ctx -> {
            assertEquals("value", ctx.blocks().get(4).text());
            return Map.of("result", "v1");
        });

        var restored = new Workspace(space.snapshot());
        runtime(restored, "result").run(validator, "校验结果", ctx -> {
            assertEquals("v1", ctx.blocks().get(4).text());
            assertEquals(5, ctx.blocks().size());
            return Map.of("feedback", "retry");
        });
        var retry = new AgentRuntime(restored, new ContextAssembler(1000, b -> b.text().length(),
                List.of(artifact("result", 1, true), artifact("feedback", 2, true))));
        var turn = retry.run(processor, "根据反馈更新结果", ctx -> {
            assertEquals("retry", ctx.blocks().get(4).text());
            assertEquals("v1", ctx.blocks().get(5).text());
            return Map.of("result", "v2");
        });
        assertEquals(4, turn.committedVersion());
        assertEquals("v2", restored.snapshot().artifacts().get("result"));
        assertEquals("v1", space.snapshot().artifacts().get("result"));
    }

    @Test void deniedWriteIsAtomic() {
        var rt = new AgentRuntime(space, new ContextAssembler(10, b -> 1, List.of()));
        var before = space.snapshot();
        assertThrows(SecurityException.class, () -> rt.run(validator, "校验结果",
                ctx -> Map.of("result", "override", "feedback", "ok")));
        assertEquals(before, space.snapshot());
    }

    @Test void changeDuringAssemblyStopsBeforeTheActorReceivesStaleInput() {
        var writer = new AgentRuntime(space, new ContextAssembler(10, b -> 1, List.of()));
        writer.run(source, "发布输入", ctx -> Map.of("input", "v1"));
        var rt = new AgentRuntime(space, new ContextAssembler(10, b -> 1, List.of(
                ContextAssembler.checkedArtifact("input", "v1"::equals),
                (view, role, task) -> {
                    writer.run(source, "更新输入", ctx -> Map.of("input", "v2"));
                    return List.of();
                })));
        assertThrows(ConcurrentModificationException.class, () ->
                rt.run(processor, "处理输入", ctx -> fail("Actor received a stale snapshot")));
        assertEquals("v2", space.snapshot().artifacts().get("input"));
    }

    @Test void staleTurnCannotOverwriteNewerWork() {
        var rt = new AgentRuntime(space, new ContextAssembler(10, b -> 1, List.of()));
        assertThrows(ConcurrentModificationException.class, () -> rt.run(processor, "更新", ctx -> {
            rt.run(processor, "插入修改", other -> Map.of("result", "新版"));
            return Map.of("result", "旧版");
        }));
        assertEquals("新版", space.snapshot().artifacts().get("result"));
    }

    @Test void visibilityAndBudget() {
        var rt = new AgentRuntime(space, new ContextAssembler(6, b -> 1, List.of((view, role, task) -> {
            assertTrue(view.artifacts().isEmpty());
            return List.of(ContextAssembler.Block.data("low", "历史", 0, false),
                    ContextAssembler.Block.data("high", "最近反馈", 9, false),
                    ContextAssembler.Block.data("required", "当前版本", -1, true));
        })));
        var ctx = rt.prepare(processor, "处理输入");
        assertEquals(List.of("low"), ctx.omitted());
        assertEquals("required", ctx.blocks().get(4).source());
        assertEquals("high", ctx.blocks().get(5).source());
    }

    @Test void missingOrOversizedInputsStopBeforeInvocation() {
        assertThrows(IllegalStateException.class, () -> runtime(space, "private").run(processor, "处理输入", ctx -> fail()));
        var rt = new AgentRuntime(space, new ContextAssembler(3, b -> 1, List.of()));
        assertThrows(IllegalStateException.class, () -> rt.run(processor, "处理输入", ctx -> fail()));
    }
}
