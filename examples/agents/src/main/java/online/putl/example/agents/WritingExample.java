package online.putl.example.agents;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.tool.Tool;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

/** Deterministic model adapters make all examples runnable offline. */
public final class WritingExample {
    static Decision.Use use(String name, Map<String, String> args) {
        return new Decision.Use(new Tool.Call(name, name, args));
    }

    static Decision write(ModelRequest request) {
        if (request.messages().stream().anyMatch(b -> b.source().equals("draft/selection"))) {
            return new Decision.Finish("小路上还留着水迹。");
        }
        if (request.turn() == 1) return use("read_draft", Map.of());
        if (request.messages().stream().anyMatch(b -> b.source().equals("task") && b.text().contains("改错"))) {
            return use("propose_edit", Map.of()).withInput(new ProposalService.Edit(0, "以经", "已经"));
        }
        return new Decision.Finish("开头可以更简洁。");
    }

    static Decision review(ModelRequest request) {
        return switch (request.turn()) {
            case 1 -> use("load_skill", Map.of("name", "fact-check"));
            case 2 -> use("read_draft", Map.of());
            case 3 -> use("search", Map.of("query", "昨夜降雨"));
            default -> new Decision.Finish("气象站记录支持文中关于昨夜降雨的描述。");
        };
    }

    public static void main(String[] args) throws Exception {
        var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        var config = new AgentConfiguration(Map.of("primary", WritingExample::write, "reviewer", WritingExample::review,
                "approver", request -> new Decision.Finish("审核完成")
                        .withValue(new ApprovalAgent.Opinion(ApprovalAgent.Verdict.PASS, "仅纠正错别字"))));
        var article = new Article("42", "author", "昨夜下了雨，小路上还留有不少水迹。");
        var delegated = new Article("44", "author", "以经放晴。");
        var grant = new ProposalService.Delegation(delegated.open("author"),
                new ProposalService.Edit(0, "以经", "已经"), Instant.now().plusSeconds(300));
        var proposals = new ProposalService(config.approvalAgent(), grant);
        var writer = config.writingAgent(proposals);
        var chat = new ChatService(writer, proposals);
        var turn = chat.send(article.open("author"), "开头哪里不通顺？", WritingAgent.Mode.MANUAL);
        out.println("写作助手  " + turn.answer());
        out.println("独立审稿  " + config.reviewAgent().review(article.open("author")).report());
        var selected = "小路上还留有不少水迹。";
        var selection = article.select("author", 1, 6, 6 + selected.length(), selected);
        var preview = writer.polish(selection);
        out.println("编辑器预览  " + preview.replacement());
        if (preview.apply("author")) out.println("应用选区  " + article.open("author").original().text());

        var draft = new Article("43", "author", "以经放晴。");
        var manual = chat.send(draft.open("author"), "改错", WritingAgent.Mode.MANUAL).operation().orElseThrow();
        var confirmed = proposals.confirm("author", manual.messageId(), manual.reference(), true);
        out.println("由我批准  待确认 → 已保存 v" + confirmed.savedVersion().orElseThrow());
        var readOnly = chat.send(draft.open("author"), "开头哪里不通顺？", WritingAgent.Mode.READ_ONLY);
        out.println("仅允许读取  " + readOnly.answer());
        var assisted = chat.send(delegated.open("author"), "改错", WritingAgent.Mode.ASSISTED).operation().orElseThrow();
        out.println("帮我批准  已代审 → 已保存 v" + assisted.savedVersion().orElseThrow() + "，" + assisted.reason());
    }
}
