import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.Role;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.SnapshotReader;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.workspace.TextSnapshot;
import online.putl.harness.v2.Harness;
import online.putl.harness.v2.Workspace;
import online.putl.harness.v2.WorkspaceContext;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Trusted sample project. No disk, model credentials or network access required. */
public class Coding {
    private static final String SOURCE = "order/OrderService.java";

    public static void main(String[] args) {
        var workspace = Workspace.builder()
                .resource(TextSnapshot.class, c -> c.input(TextSnapshot.class))
                .resource("reader", Coding::reader, TextSnapshot.class)
                .resource("rules", Coding::rules, TextSnapshot.class)
                .resource("skills", Coding::skills, TextSnapshot.class)
                .build();
        var coding = Harness.builder().model(Coding::decide).workspace(workspace).build();

        var project = new TextSnapshot(Map.of(
                "AGENTS.md", "Report errors without editing.",
                "order/AGENTS.md", "Keep two decimal places using HALF_UP.",
                "order/.skills/rounding.md", "Check currency rounding.\nFull instructions stay local.",
                SOURCE, "return total.setScale(2, RoundingMode.DOWN);"), List.of("AGENTS.md"));
        try (var session = coding.open(project)) {
            var result = session.run("Check the rounding rule in " + SOURCE);
            if (result.status() != RunResult.Status.COMPLETED) throw new IllegalStateException(result.message());
            System.out.println(result.message());
        }
    }

    private static void reader(WorkspaceContext context) {
        var files = context.get(TextSnapshot.class);
        context.tool(SnapshotReader.tool("read", () -> files,
                i -> SOURCE.equals(i.call().arguments().get("path")), 4096));
    }

    private static void rules(WorkspaceContext context) {
        var files = context.get(TextSnapshot.class);
        var root = files.readPage("AGENTS.md", null, 0, 4096).excerpt().text();
        var local = new HashMap<Role, String>();
        context.on(TextEvidence.class, (role, read) -> {
            if (read.resource().startsWith("order/")) {
                local.computeIfAbsent(role, key -> files.readPage("order/AGENTS.md", null, 0, 4096).excerpt().text());
            }
        });
        context.contribute(view -> {
            view.instruction("AGENTS.md", root);
            if (local.containsKey(view.role())) view.instruction("order/AGENTS.md", local.get(view.role()));
        });
    }

    private static void skills(WorkspaceContext context) {
        var files = context.get(TextSnapshot.class);
        var active = new HashSet<Role>();
        context.on(TextEvidence.class, (role, read) -> {
            if (read.resource().startsWith("order/")) active.add(role);
        });
        context.data((artifacts, role, task) -> {
            if (!active.contains(role)) return List.of();
            var page = files.readPage("order/.skills/rounding.md", null, 0, 4096);
            return List.of(Block.data("skill/rounding", page.excerpt().text().lines().findFirst().orElseThrow(), 1, false));
        });
    }

    private static Decision decide(ModelRequest request) {
        var selected = request.messages().stream().map(Block::source)
                .filter(name -> name.startsWith("@rule/") || name.startsWith("skill/")).toList();
        System.out.println("Turn " + request.turn() + " " + selected);
        if (request.turn() == 1) {
            return new Decision.Use(new Tool.Call("lookup", "read", Map.of("path", SOURCE, "version", "", "start", "0")));
        }
        var code = request.observations().get(0).text();
        boolean halfUp = request.messages().stream()
                .anyMatch(b -> b.source().equals("@rule/order/AGENTS.md") && b.text().contains("HALF_UP"));
        if (halfUp && selected.contains("skill/rounding") && code.contains("RoundingMode.DOWN")) {
            return new Decision.Finish("OrderService uses DOWN. The order module requires HALF_UP.");
        }
        return new Decision.Ask("Check the project rules and source.");
    }
}
