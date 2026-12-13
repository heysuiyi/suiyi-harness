import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.CompletionChecks;
import online.putl.harness.core.RunResult;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.v2.Harness;
import online.putl.harness.v2.HarnessRuntime;
import online.putl.harness.v2.Workspace;
import online.putl.harness.v2.WorkspaceContext;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** A host-supplied conversation selects the article. Only the approved draft reaches the editor. */
public class Writing {
    record Address(String user, String conversation) {}

    record WritingWorkspace(Map<Address, String> articles) implements Workspace {
        public void prepare(WorkspaceContext context) {
            var address = context.input(Address.class);
            var read = new Tool.Spec("readArticle", "Read the current article", Map.of());
            context.tool(new Tool(read, i -> articles.containsKey(address), i -> articles.get(address)));
            context.data(ContextAssembler.artifact("draft", 1, false));
        }
    }

    public static void main(String[] args) {
        var address = new Address("reader", "chapter-1");
        var workspace = new WritingWorkspace(Map.of(address, "The rain stopped. The path was still wet."));
        var builder = Harness.builder().model(Writing::decide).workspace(workspace);
        var solo = builder.build();

        var author = new AgentProfile(new Role("author", "Publish a draft", Set.of("draft"), Set.of("draft")),
                Set.of("readArticle"));
        var editor = new AgentProfile(new Role("editor", "Review the draft", Set.of("draft"), Set.of()), Set.of());
        var team = builder.runtime((task, tools) -> List.of(
                new HarnessRuntime.Stage(author, task, CompletionChecks.publishes("draft")),
                new HarnessRuntime.Stage(editor, "Review the published draft"))).build();

        for (var harness : List.of(solo, team)) {
            try (var session = harness.open(address)) {
                var result = session.run("Extract the first sentence.");
                if (result.status() != RunResult.Status.COMPLETED) throw new IllegalStateException(result.message());
                System.out.println(result.message());
            }
        }
    }

    private static Decision decide(ModelRequest request) {
        var actor = request.context().roleId();
        if (actor.equals("editor")) {
            var draft = request.messages().stream().filter(b -> b.source().equals("draft")).findFirst().orElseThrow();
            return new Decision.Finish("Reviewed draft - " + draft.text());
        }
        if (request.turn() == 1) return new Decision.Use(new Tool.Call("read", "readArticle", Map.of()));
        var article = request.observations().get(0).text();
        var sentence = article.substring(0, article.indexOf('.') + 1);
        if (actor.equals("author")) return new Decision.Finish("Published", Map.of("draft", sentence));
        return new Decision.Finish("Solo draft - " + sentence);
    }
}
