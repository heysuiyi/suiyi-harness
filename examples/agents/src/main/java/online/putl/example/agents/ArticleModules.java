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

    private static final class Evidence { boolean read; }

    static final WorkspaceModule READ = w -> w.resource(Evidence.class, c -> new Evidence()).resource("reader", ctx -> {
        var draft = ctx.get(Article.Access.class);
        var evidence = ctx.get(Evidence.class);
        ctx.authorizingRequests(request -> draft.sendable());
        ctx.contribute(view -> {
            if (draft.current()) view.target("read_draft", draft.target());
            else view.disable("read_draft");
        });
        ctx.tool(Tool.responding(new Tool.Spec("read_draft", "读取当前稿件", Map.of()),
                i -> i.target().filter(draft.target()::equals).isPresent() && draft.current(),
                (i, progress) -> {
                    if (!draft.current()) return Tool.Result.denied();
                    evidence.read = true;
                    return Tool.Result.next(new Observation.Output(draft.original().text()));
                }));
    }, Article.Access.class, Evidence.class);

    static WorkspaceModule edits(ProposalService proposals) {
        return w -> w.resource("edits", ctx -> {
            var input = ctx.input(WritingAgent.ChatInput.class);
            var draft = input.draft();
            if (input.mode() == WritingAgent.Mode.READ_ONLY || !draft.editable()) return;
            var evidence = ctx.get(Evidence.class);
            ctx.contribute(view -> {
                if (evidence.read && draft.editable()) view.target("propose_edit", draft.target());
                else view.disable("propose_edit");
            });
            ctx.tool(Tool.bound(new Tool.Spec("propose_edit", "提交一处改稿提案", Map.of()),
                    ProposalService.Edit.class, edit -> edit.matches(draft),
                    (call, edit) -> evidence.read && call.target().filter(draft.target()::equals).isPresent()
                            && draft.editable(),
                    (call, edit, progress) -> proposals.create(input, edit)
                            .map(Tool.Result::pause).orElseGet(Tool.Result::denied)));
        }, Evidence.class);
    }
}
