package online.putl.example.agents;

import online.putl.harness.Harness;
import online.putl.harness.TaskRequest;
import online.putl.harness.Workspace;
import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.agent.Skill;
import online.putl.harness.client.ModelClient;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.core.RunResult;
import online.putl.harness.module.WorkspaceModule;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Plain Java factories. An application can expose the same methods as beans. */
final class AgentConfiguration {
    private final Map<String, ModelClient> models;
    private final Properties config = new Properties();
    private final Skill check = Skill.from(AgentConfiguration.class, "fact-check");
    private final WorkspaceModule factCheck = ArticleModules.factCheck(check);

    AgentConfiguration(Map<String, ModelClient> models) throws IOException {
        this.models = Map.copyOf(models);
        try (var in = AgentConfiguration.class.getResourceAsStream("/agents.properties")) {
            config.load(in);
        }
    }

    private Harness.Builder bind(AgentDefinition identity, Workspace workspace) {
        var prefix = identity.name() + ".";
        var options = HarnessOptions.builder().runtime(r -> r
                .maxTurns(Integer.parseInt(config.getProperty(prefix + "max-turns")))
                .maxConflictReplans(0)).build();
        return Harness.builder().agent(identity).workspace(workspace).options(options)
                .model(models.get(config.getProperty(prefix + "model"))).stopOnToolFailure();
    }

    WritingAgent writingAgent(ProposalService proposals) {
        var identity = AgentDefinition.from(WritingAgent.class);
        var chat = bind(identity, Workspace.builder()
                .resource(Article.Access.class, c -> c.input(WritingAgent.ChatInput.class).draft())
                .install(ArticleModules.READ).install(factCheck).install(ArticleModules.edits(proposals))
                .build()).build();
        var polish = Skill.from(AgentConfiguration.class, "polish");
        var editor = bind(identity, Workspace.builder()
                .install(ArticleModules.SELECTION).skill(polish).install(ArticleModules.NO_TOOLS).build()).build();

        return new WritingAgent() {
            @Override public ChatTurn chat(ChatInput input) {
                try (var session = chat.open(input)) {
                    var task = new TaskRequest(input.task());
                    var result = input.requiresFactCheck() ? session.run(task, List.of(check.name())) : session.run(task);
                    return ChatTurn.from(result);
                }
            }

            @Override public EditPreview polish(Article.Selection selection) {
                try (var session = editor.open(selection)) {
                    var result = session.run(new TaskRequest("只返回选区替换文本"), List.of(polish.name()));
                    if (result.status() != RunResult.Status.COMPLETED || result.message().isBlank()) {
                        throw new IllegalStateException("No valid preview");
                    }
                    return new EditPreview(selection, result.message());
                }
            }
        };
    }

    ReviewAgent reviewAgent() {
        var review = bind(AgentDefinition.from(ReviewAgent.class), Workspace.builder()
                .resource(Article.Access.class, c -> c.input(Article.Access.class))
                .install(ArticleModules.READ).install(factCheck).install(Workspace.skillLoader()).build()).build();
        return draft -> {
            try (var session = review.open(draft)) {
                var result = session.run("独立审稿并核对事实");
                return new ReviewAgent.ArticleReview(result.status(), result.message());
            }
        };
    }
}
