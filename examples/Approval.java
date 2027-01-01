import online.putl.harness.approval.ApprovalDecision;
import online.putl.harness.approval.ReviewSpec;
import online.putl.harness.approval.RiskLevel;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.Harness;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** A host changes the active draft while waiting for approval. Only in-memory data is edited. */
public class Approval {
    record Draft(String id, int version, String text) {
        String key() { return id + "#" + version; }
    }

    static final class Editor {
        final AtomicReference<Draft> active = new AtomicReference<>(new Draft("A", 1, "first"));
        int writes;

        ApprovalDecision approve(String target) {
            System.out.println("Approval requested for " + target);
            if (target.equals("A#1")) active.set(new Draft("B", 1, "second"));
            return ApprovalDecision.ALLOW;
        }

        String save(Tool.Invocation action) {
            var original = active.get();
            var updated = new Draft(original.id(), original.version() + 1, action.call().arguments().get("text"));
            if (!original.key().equals(action.target().orElseThrow()) || !active.compareAndSet(original, updated)) {
                throw new IllegalStateException("Draft changed during save");
            }
            writes++;
            return "Saved " + updated.id();
        }
    }

    public static void main(String[] args) {
        var editor = new Editor();
        Workspace workspace = context -> {
            context.contribute(view -> {
                var draft = editor.active.get();
                view.fact("activeDraft", draft.id());
                view.target("edit", draft.key());
            });
            var edit = new Tool.Spec("edit", "Update the active draft", Map.of("text", "Replacement text"));
            context.tool(Tool.of(edit, i -> true, editor::save), ExecutionMode.SERIAL,
                    ReviewSpec.of(RiskLevel.HIGH).callMaterial(i -> i.target().orElseThrow()));
        };

        var harness = Harness.builder().workspace(workspace)
                .approvalMode("review", "Review", "Confirm the target",
                        request -> request.decide(item -> editor.approve(item.material(String.class).orElseThrow())))
                .defaultApproval("review").decisions(request -> {
            if (request.turn() == 1) return new Decision.Use(new Tool.Call("save", "edit", Map.of("text", "updated")));
            var result = request.observations().get(0);
            if (result.status() == Observation.Status.DENIED) {
                return new Decision.Ask("The active draft changed. Which draft should I edit?");
            }
            return new Decision.Finish(result.text());
        }).build();

        try (var session = harness.conversation()) {
            var first = session.prompt("Edit draft A.").result();
            System.out.println(first.status() + " - " + first.message());
            if (first.status() != RunResult.Status.NEEDS_INPUT || editor.writes != 0) throw new AssertionError();

            var next = session.prompt("Edit the active draft B.").result();
            System.out.println(next.status() + " - " + next.message());
            if (next.status() != RunResult.Status.COMPLETED || editor.writes != 1
                    || !editor.active.get().equals(new Draft("B", 2, "updated"))) throw new AssertionError();
        }
    }
}
