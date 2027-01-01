import online.putl.harness.Harness;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.tool.Tool;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** 读稿后只创建待确认记录。后续请求由宿主重新校验用户、权限和稿件版本。 */
public class Proposal {
    record Plan(String target, String markdown) {}
    record Usage(int tokens) {}

    public static void main(String[] args) {
        var pending = new HashMap<String, Plan>();
        var plan = new Plan("draft-42#7", "私有计划".repeat(16_000));
        var read = Tool.of(new Tool.Spec("read", "读取当前稿件", Map.of()),
                i -> true, i -> "雨停了，小路还湿着。");
        var propose = Tool.bound(new Tool.Spec("propose", "提交修改计划供作者确认", Map.of()),
                Plan.class, p -> !p.markdown().isBlank(),
                (i, p) -> i.target().orElseThrow().equals(p.target()),
                (i, p, progress) -> {
                    var reference = UUID.randomUUID().toString();
                    pending.put(reference, p);
                    return Tool.Result.pause(reference);
                });

        var agent = Harness.builder().tool(read).tool(propose).maxTurns(2).contextBudget(16_384)
                .workspace(c -> c.contribute(view -> view.target("propose", "draft-42#7")))
                .decisions(request -> {
                    if (request.toString().contains("私有计划")) throw new AssertionError();
                    if (request.turn() == 1) {
                        return new Decision.Use(new Tool.Call("1", "read", Map.of())).withMetadata(new Usage(40));
                    }
                    if (!request.observations().get(0).text().contains("雨停了")) throw new AssertionError();
                    // 适配器把宿主保存的计划绑定给工具，公开参数只包含允许进入历史的内容。
                    return new Decision.Use(new Tool.Call("2", "propose", Map.of()))
                            .withInput(plan).withMetadata(new Usage(60));
                }).build();

        var result = agent.run("读稿后提交修改计划").result();
        if (result.status() != RunResult.Status.NEEDS_INPUT) throw new AssertionError(result.status());
        var reference = result.pauseReference().orElseThrow();
        if (pending.size() != 1 || !plan.equals(pending.get(reference)) || result.trace().size() != 2
                || result.toString().contains(reference) || result.toString().contains("私有计划")) {
            throw new AssertionError("请检查提案内容、决策轮次及私有数据隔离");
        }
        int tokens = result.metadata(Usage.class).stream().mapToInt(Usage::tokens).sum();
        var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        out.printf("已提交 %d 字符的计划，等待作者确认。共 %d 轮，模拟用量 %d token。%n",
                plan.markdown().length(), result.trace().size(), tokens);
    }
}
