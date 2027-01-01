package online.putl.example.agents;

import online.putl.harness.*;
import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.approval.*;
import online.putl.harness.client.*;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.tool.*;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

import static online.putl.example.agents.DraftEdits.*;
import static online.putl.harness.runtime.tool.ExecutionMode.*;

/** One writing assistant, one edit tool, three user choices. All models run locally and deterministically. */
public final class BatchWritingExample {
    private record Input(Message message, boolean delegatedWrites) {}

    private final DraftEdits service;
    private final Harness writer;

    BatchWritingExample(DraftEdits service, ApprovalAgent reviewer, DecisionSource model) {
        this.service = service;
        var workspace = Workspace.builder().resource("drafts", this::drafts).build();
        writer = Harness.builder().agent(AgentDefinition.from(WritingAgent.class))
                .decisions(model).workspace(workspace).standardApprovals()
                .approvalMode("agent-review", "智能审批", "委托范围内由审核助手判断",
                        new AgentApproval(service, reviewer, Duration.ofSeconds(5)))
                .maxTurns(3).maxCallsPerTurn(3).maxToolCalls(6).build();
    }

    RunResult send(Message message, String selectedMode) {
        // The product verifies the selection and the scope. Here the owner may choose any registered mode.
        if (selectedMode != null && writer.approvalModes().stream().noneMatch(m -> m.id().equals(selectedMode))) {
            throw new IllegalArgumentException("Unavailable mode");
        }
        RunResult result;
        try (var session = writer.conversation(new Input(message, "agent-review".equals(selectedMode)))) {
            var task = new TaskRequest("只修正所选稿件开头的错别字");
            result = selectedMode == null ? session.prompt(task).result() : session.prompt(task).approvalMode(selectedMode).result();
        }
        service.activate(message, result);
        return result;
    }

    private void drafts(WorkspaceContext ctx) {
        var input = ctx.input(Input.class);
        var message = input.message();
        var targets = message.targets();
        ctx.communication(new Communication() {
            @Override public Optional<String> deferTools(PendingBatch batch) { return service.save(message, batch); }
        });
        ctx.data((snapshot, role, task) -> List.of(ContextAssembler.Block.data("draft/count",
                Integer.toString(targets.size()), 0, true)));
        ctx.authorizingRequests(r -> targets.stream().allMatch(t -> service.access(message.user(), t).sendable()));
        var read = new boolean[targets.size()];
        ctx.tool(Tool.of(new Tool.Spec("read_draft", "按所选顺序读取稿件", Map.of("slot", "从 0 开始的序号")),
                i -> {
                    int slot = slot(i.call());
                    return slot >= 0 && slot < targets.size();
                }, i -> {
                    int slot = slot(i.call());
                    var target = targets.get(slot);
                    var draft = service.access(message.user(), target);
                    if (!draft.sendable() || draft.original().version() != target.version()) {
                        throw new IllegalStateException("Draft unavailable");
                    }
                    read[slot] = true;
                    return draft.original().text();
                }), PARALLEL, ReviewSpec.of(RiskLevel.LOW));

        ctx.contribute(view -> {
            if (message.readOnly()) view.disable("edit_draft");
        });
        var edit = Tool.bound(new Tool.Spec("edit_draft", "替换已读稿件的开头", Map.of()), Edit.class,
                e -> e.slot() >= 0 && e.slot() < targets.size() && !e.before().isBlank()
                        && !e.after().isBlank() && !e.before().equals(e.after()),
                (i, e) -> !message.readOnly() && read[e.slot()] && service.editable(fix(message, e)),
                (i, e, progress) -> service.submit(message, e, input.delegatedWrites()));
        ctx.tool(edit, SERIAL, ReviewSpec.of(RiskLevel.NORMAL).allowInputHandoff()
                .material(e -> fix(message, e)));
    }

    private static int slot(Tool.Call call) {
        try { return Integer.parseInt(call.arguments().get("slot")); }
        catch (NumberFormatException malformed) { return -1; }
    }

    static Decision write(TurnRequest request) {
        var calls = new ArrayList<Decision.Use>();
        if (request.turn() == 1) {
            int count = Integer.parseInt(request.messages().stream().filter(b -> b.source().equals("draft/count"))
                    .findFirst().orElseThrow().text());
            for (int i = 0; i < count; i++) {
                calls.add(new Decision.Use(new Tool.Call("read-" + i, "read_draft", Map.of("slot", "" + i))));
            }
        } else if (request.turn() == 2 && request.tools().stream().anyMatch(t -> t.name().equals("edit_draft"))) {
            var corrections = Map.of("以经", "已经", "在接再厉", "再接再厉", "做为", "作为");
            for (var observation : request.observations()) {
                int i = slot(observation.call());
                corrections.forEach((before, after) -> {
                    if (observation.text().startsWith(before)) {
                        calls.add(new Decision.Use(new Tool.Call("edit-" + i, "edit_draft", Map.of()))
                                .withInput(new Edit(i, before, after)));
                    }
                });
            }
        }
        if (calls.isEmpty()) {
            long saved = request.observations().stream().filter(o -> o.call().name().equals("edit_draft")
                    && o.text().equals("已保存")).count();
            return new Decision.Finish("本次已保存 " + saved + " 篇");
        }
        return calls.size() == 1 ? calls.get(0) : new Decision.Batch(calls);
    }

    public static void main(String[] args) throws Exception {
        var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        var config = new AgentConfiguration(Map.of("approver", r -> new Decision.Finish("审核完成")
                .withValue(new ApprovalAgent.Opinion(ApprovalAgent.Verdict.PASS, "符合委托"))));
        for (var mode : List.of("manual", "agent-review", "full-access")) {
            var service = new DraftEdits(Clock.systemUTC(), Map.of("spring", new Article("spring", "author", "以经放晴。"),
                    "summer", new Article("summer", "author", "在接再厉。")));
            var message = service.open("author", List.of("spring", "summer"), false);
            service.delegate(fix(message, new Edit(0, "以经", "已经")), Instant.now().plusSeconds(300));
            var app = new BatchWritingExample(service, config.approvalAgent(), BatchWritingExample::write);
            var result = app.send(message, mode);
            if (result.pauseReference().isPresent()) {
                var ref = result.pauseReference().get();
                var entries = service.entries("author", ref);
                out.println(mode + "  尚未写入  " + entries.stream().map(Entry::decision).toList());
                out.println("本人勾选第二项后  " + service.confirm("author", ref, Set.of(1)));
            } else out.println(mode + "  " + result.message());
        }
    }
}
