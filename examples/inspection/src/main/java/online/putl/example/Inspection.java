package online.putl.example;

import online.putl.harness.ContextAssembler;
import online.putl.harness.Harness;
import online.putl.harness.HarnessRuntime;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.core.RunResult;
import online.putl.harness.module.WorkspaceModule;
import online.putl.harness.runtime.environment.ProjectEnvironment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Run from examples/inspection. The model is a deterministic policy, with no external service. */
public final class Inspection {
    private static final Path SAMPLE = Path.of("sample");

    public static void main(String[] args) {
        var role = new Role("inspector", "Check measured times against the batch specification", Set.of("readSteps"));
        WorkspaceModule rules = w -> w.resource("batch-rules", c -> {
            var environment = new ProjectEnvironment(c.get(Path.class), Path.of("."), "CHECK.md", 2048);
            var instructions = environment.inspect(role).instructions();
            c.contribute(view -> instructions.forEach(rule -> view.instruction(rule.source(), rule.text())));
        }, Path.class);
        WorkspaceModule steps = w -> w.resource("steps", c -> {
            var root = c.get(Path.class);
            c.tool(Tool.of(new Tool.Spec("readSteps", "Read step names and durations in seconds", Map.of()),
                    invocation -> invocation.role().equals(role), invocation -> readSteps(root)));
        }, Path.class);
        var workspace = Workspace.builder().install(rules).install(steps)
                .resource(Path.class, c -> c.input(Path.class)).build();

        DecisionSource policy = request -> {
            if (request.turn() == 1) {
                return new Decision.Use(new Tool.Call("measure", "readSteps", Map.of()));
            }
            var observation = request.observations().get(0);
            if (observation.status() != Observation.Status.SUCCESS) {
                return new Decision.Ask("Check sample/steps.csv and retry");
            }
            int total = 0;
            for (String row : observation.text().lines().toList()) {
                if (!row.matches("[a-z]+,[0-9]+")) throw new IllegalArgumentException("Invalid step");
                total = Math.addExact(total, Integer.parseInt(row.split(",")[1]));
            }
            return new Decision.Finish("Batch duration: " + total + " seconds");
        };

        var options = HarnessOptions.builder().runtime(r -> r.maxTurns(2))
                .context(c -> c.maxContextUnits(4096)).build();
        var harness = Harness.builder().decisions(policy).workspace(workspace).options(options)
                .runtime((task, tools) -> List.of(new HarnessRuntime.Stage(role, task, Inspection::verified)))
                .build();
        try (var session = harness.conversation(SAMPLE)) {
            var result = session.prompt("Sum the step durations and verify the total").result();
            if (result.status() != RunResult.Status.COMPLETED) {
                throw new IllegalStateException(result.status() + " " + result.message());
            }
            System.out.printf("%s (%d turns)%n", result.message(), result.trace().size());
        }
    }

    private static boolean verified(TurnRequest request, Decision.Finish finish) {
        return finish.changes().isEmpty()
                && request.observations().stream().anyMatch(o -> o.status() == Observation.Status.SUCCESS)
                && request.messages().stream().filter(b -> b.kind() == ContextAssembler.Kind.INSTRUCTION)
                        .flatMap(b -> b.text().lines()).anyMatch(finish.answer()::equals);
    }

    private static String readSteps(Path root) throws IOException {
        Path file = root.resolve("steps.csv");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing sample data");
        return Files.readString(file);
    }
}
