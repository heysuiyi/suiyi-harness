import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.Harness;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.core.RunResult;
import online.putl.harness.resources.SnapshotResources;
import online.putl.harness.runtime.tool.SnapshotReader;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.workspace.TextSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Two modules of an immutable sample project. No disk, credentials or network required. */
public class SnapshotProject {
    private static final String ORDER = "order/OrderService.java";
    private static final String TAX = "tax/TaxService.java";

    public static void main(String[] args) {
        var sources = Set.of(ORDER, TAX);
        var trusted = Set.of("AGENTS.md", "order/AGENTS.md", "tax/AGENTS.md");
        var workspace = Workspace.builder()
                .resource(TextSnapshot.class, c -> c.input(TextSnapshot.class))
                .resource("reader", c -> c.tool(SnapshotReader.tool("read", () -> c.get(TextSnapshot.class),
                        i -> sources.contains(i.call().arguments().get("path")), 4096)), TextSnapshot.class)
                .resource(SnapshotResources.instructions("AGENTS.md", 4096, (role, path) -> trusted.contains(path)))
                .resource(SnapshotResources.skillSummaries(".skills", 256, (role, path) -> true))
                .build();
        var coding = Harness.builder().decisions(SnapshotProject::decide).workspace(workspace).build();
        var project = new TextSnapshot(Map.of(
                "AGENTS.md", "Report errors without editing.",
                "order/AGENTS.md", "Keep two decimal places using HALF_UP.",
                "order/.skills/rounding.md", "Check currency rounding.\nFull instructions stay local.",
                "tax/AGENTS.md", "Use HALF_EVEN for tax adjustments.",
                ORDER, "return total.setScale(2, RoundingMode.DOWN);",
                TAX, "return tax.setScale(2, RoundingMode.HALF_EVEN);"), List.of());
        try (var session = coding.conversation(project)) {
            var result = session.prompt("Check rounding in " + ORDER + " and " + TAX).result();
            if (result.status() != RunResult.Status.COMPLETED) throw new IllegalStateException(result.message());
            System.out.println(result.message());
        }
    }

    // A deterministic stand-in for the model. Each step uses only the current request.
    private static Decision decide(TurnRequest request) {
        var selected = request.messages().stream().map(Block::source)
                .filter(name -> name.startsWith("@rule/") || name.startsWith("skill/")).toList();
        System.out.println("Turn " + request.turn() + " " + selected);
        if (request.turn() == 1) return read(ORDER);
        var code = request.observations().get(request.observations().size() - 1).text();
        if (request.turn() == 2 && code.contains("RoundingMode.DOWN")
                && selected.contains("skill/order/.skills/rounding.md")
                && request.messages().stream().anyMatch(b -> b.text().contains("HALF_UP"))) {
            return read(TAX);
        }
        if (request.turn() == 3 && code.contains("RoundingMode.HALF_EVEN")
                && selected.equals(List.of("@rule/AGENTS.md", "@rule/tax/AGENTS.md"))) {
            return new Decision.Finish("OrderService needs HALF_UP. TaxService already uses HALF_EVEN.");
        }
        return new Decision.Ask("Check the project rules and source.");
    }

    private static Decision read(String path) {
        return new Decision.Use(new Tool.Call(path, "read", Map.of("path", path, "version", "", "start", "0")));
    }
}
