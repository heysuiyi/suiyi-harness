package online.putl.example.agents;

import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.agent.Skill;
import online.putl.harness.module.WorkspaceModule;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.List;
import java.util.Map;

final class ArticleModules {
    static final WorkspaceModule NO_TOOLS = w -> w.resource("no-tools", ctx -> {
        ctx.contribute(view -> view.role().allowedTools().forEach(view::disable));
        ctx.guard(call -> false);
    });

    static final WorkspaceModule SELECTION = w -> w.resource("selection", ctx -> {
        var selection = ctx.input(Article.Selection.class);
        ctx.authorizingRequests(request -> selection.draft().sendable() && selection.draft().editable());
        ctx.data((snapshot, role, task) -> List.of(Block.data("draft/selection", selection.text(), 0, true)));
    });

    // This offline example searches a fixed public index with no session data.
    private static final Tool SEARCH = new Tool(new Tool.Spec("search", "查询公开资料", Map.of("query", "关键词")),
            i -> true, i -> "气象站记录，昨夜有雨。");

    static WorkspaceModule factCheck(Skill skill) {
        return w -> w.skill(skill).tool(SEARCH);
    }

    static final WorkspaceModule READ = w -> w.resource("reader", ctx -> {
        var draft = ctx.get(Article.Access.class);
        ctx.authorizingRequests(request -> draft.sendable());
        ctx.contribute(view -> {
            if (draft.current()) view.target("read_draft", draft.target());
            else view.disable("read_draft");
        });
        ctx.tool(Tool.responding(new Tool.Spec("read_draft", "读取当前稿件", Map.of()),
                i -> i.target().filter(draft.target()::equals).isPresent() && draft.current(),
                (i, progress) -> draft.current()
                        ? Tool.Result.next(new Observation.Output(draft.original().text()))
                        : Tool.Result.denied()));
    }, Article.Access.class);
}
