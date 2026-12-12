package online.putl.example;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.ProjectEnvironment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;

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
        var workspace = new Workspace("Inspect a packing line", "Read only", Map.of());
        var runtime = new AgentRuntime(workspace, new ContextAssembler(4096, b -> b.text().length(), List.of()));
        var environment = new ProjectEnvironment(SAMPLE, Path.of("."), "CHECK.md", 2048);
        var role = new Role("inspector", "Check measured times against the batch specification", Set.of(), Set.of());
        var profile = new AgentProfile(role, Set.of("readSteps"));
        var reader = new Tool(new Tool.Spec("readSteps", "Read step names and durations in seconds", Map.of()),
                invocation -> invocation.role().equals(role), invocation -> readSteps());

        ModelClient policy = request -> {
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

        // Only a measured result matching the independently supplied project rule is acceptable.
        var result = runtime.agent(profile, environment, new ToolRegistry(List.of(reader)), policy)
                .requiring((request, finish) -> finish.changes().isEmpty()
                        && request.observations().stream().anyMatch(o -> o.status() == Observation.Status.SUCCESS)
                        && request.messages().stream().filter(b -> b.kind() == ContextAssembler.Kind.INSTRUCTION)
                                .flatMap(b -> b.text().lines()).anyMatch(finish.answer()::equals))
                .run("Sum the step durations and verify the total", 2);
        if (result.status() != RunResult.Status.COMPLETED) {
            throw new IllegalStateException(result.status() + " " + result.message());
        }
        System.out.printf("%s (%d turns)%n", result.message(), result.trace().size());
    }

    private static String readSteps() throws IOException {
        Path file = SAMPLE.resolve("steps.csv");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing sample data");
        return Files.readString(file);
    }
}
