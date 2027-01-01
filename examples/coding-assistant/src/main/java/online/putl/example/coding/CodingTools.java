package online.putl.example.coding;

import online.putl.harness.Workspace;
import online.putl.harness.approval.ReviewSpec;
import online.putl.harness.approval.RiskLevel;
import online.putl.harness.runtime.observation.Observation.Output;
import online.putl.harness.runtime.tool.Tool;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.util.Map;
import java.util.Optional;

import static online.putl.harness.runtime.tool.ExecutionMode.*;

final class CodingTools {
    private static final String PATH = "Project-relative path using /, or . for the root directory";
    private static final String OFFSET = "Zero-based result offset as decimal text. Start at 0, then use next offset";
    private static final ReviewSpec<Object> READ = ReviewSpec.of(RiskLevel.LOW);
    private static final ReviewSpec<Object> CHANGE = ReviewSpec.of(RiskLevel.HIGH);

    static Workspace workspace(Project project, Shell shell, Terminal terminal) throws IOException {
        String instructions = project.instructions();
        var workspace = Workspace.builder()
                .resource("project", context -> context.contribute(view -> {
                    if (!instructions.isBlank()) view.instruction("AGENTS.md", instructions);
                }))
                .tool(Tool.of(new Tool.Spec("ls", "List one directory", Map.of("path", PATH, "offset", OFFSET)),
                        i -> true, i -> project.list(i.call().arguments().get("path"), offset(i))), PARALLEL, READ)
                .tool(Tool.of(new Tool.Spec("read", "Read up to 12000 UTF-16 code units of a UTF-8 file",
                        Map.of("path", PATH, "offset", "Zero-based character offset as decimal text, start at 0")),
                        i -> true, i -> project.read(i.call().arguments().get("path"), offset(i))), PARALLEL, READ)
                .tool(search(project, "grep", "Search lines recursively for case-sensitive literal text"), PARALLEL, READ)
                .tool(search(project, "find", "Find files recursively by name or relative glob, e.g. *.java or src/**/*.java"),
                        PARALLEL, READ);

        var skills = project.skills(terminal::log);
        if (!skills.isEmpty()) {
            skills.forEach(workspace::skill);
            workspace.install(Workspace.skillLoader());
        }

        if (terminal.interactive()) {
            registerChanges(workspace, project);
            var spec = new Tool.Spec("shell", "Run a command in the project root via "
                    + (System.getProperty("os.name").startsWith("Windows") ? "cmd.exe" : "/bin/sh"),
                    Map.of("command", "A non-interactive command, 30 second limit"));
            workspace.tool(Tool.of(spec, i -> true, (i, progress) -> {
                var result = shell.run(i.call().arguments().get("command"), i.cancelled());
                return result.success() ? Tool.Result.next(new Output(result.text())) : Tool.Result.failed(result.text());
            }), SERIAL, CHANGE.callMaterial(i -> "UNSANDBOXED. Can access files outside this project.\n"
                    + "Output goes to the model and local history.\n" + i.call().arguments().get("command")));
        }
        return workspace.build();
    }

    private static void registerChanges(Workspace.Builder workspace, Project project) {
        var review = CHANGE.material(Project.Change::preview);
        Tool.CommandFactory<Project.Change> prepare = i -> {
            var args = i.call().arguments();
            try {
                return Optional.of(i.call().name().equals("write")
                        ? project.create(args.get("path"), args.get("content"))
                        : project.edit(args.get("path"), args.get("oldText"), args.get("newText")));
            } catch (IOException | InvalidPathException unsafe) {
                return Optional.empty();
            }
        };
        Tool.BoundResponder<Project.Change> apply = (i, change, progress) ->
                project.apply(change, i.cancelled())
                        ? Tool.Result.next(new Output("Saved " + change.path()))
                        : Tool.Result.conflict("File changed during review. Read it again.");
        workspace.tool(Tool.prepared(new Tool.Spec("write", "Create a new file in an existing directory",
                Map.of("path", PATH, "content", "Complete file text")), i -> true, prepare, apply), SERIAL, review);
        workspace.tool(Tool.prepared(new Tool.Spec("edit", "Replace a unique exact substring in an existing file",
                Map.of("path", PATH, "oldText", "Exact text including whitespace", "newText", "Replacement")),
                i -> true, prepare, apply), SERIAL, review);
    }

    private static Tool<Void> search(Project project, String name, String description) {
        return Tool.of(new Tool.Spec(name, description, Map.of("path", PATH, "query", description, "offset", OFFSET)),
                i -> true, i -> project.search(i.call().arguments().get("path"), i.call().arguments().get("query"),
                        name.equals("find"), offset(i), i.cancelled()));
    }

    private static int offset(Tool.Invocation invocation) {
        return Integer.parseInt(invocation.call().arguments().get("offset"));
    }
}
