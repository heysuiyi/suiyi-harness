package online.putl.example.agents;

import online.putl.harness.ContextAssembler.Block;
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
import java.util.HashMap;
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

    private Harness.Builder settings(AgentDefinition identity) {
        var prefix = identity.name() + ".";
        var options = HarnessOptions.builder().runtime(r -> r
                .maxTurns(Integer.parseInt(config.getProperty(prefix + "max-turns")))
                .maxConflictReplans(0)).build();
        return Harness.builder().options(options)
                .model(models.get(config.getProperty(prefix + "model"))).stopOnToolFailure();
    }

    WritingAgent writingAgent(ProposalService proposals) {
        var identity = AgentDefinition.from(WritingAgent.class);
        var workspace = Workspace.builder()
                .resource(Article.Access.class, c -> c.input(WritingAgent.ChatInput.class).draft())
                .install(ArticleModules.READ).install(factCheck).install(ArticleModules.edits(proposals))
                .build();
        var primary = config.getProperty("writing.model");
        var channels = new HashMap<String, Harness>();
        channels.put(primary, settings(identity).agent(identity).workspace(workspace).build());
        for (var name : config.getProperty("writing.alternatives", "").split(",")) {
            var channel = name.strip();
            if (!channel.isEmpty() && models.containsKey(channel)) {
                channels.put(channel, settings(identity).agent(identity).workspace(workspace)
                        .model(models.get(channel)).build());
            }
        }
        var polish = Skill.from(AgentConfiguration.class, "polish");
        var editor = settings(identity).agent(identity).workspace(Workspace.builder()
                .install(ArticleModules.SELECTION).skill(polish).install(ArticleModules.NO_TOOLS).build()).build();

        return new WritingAgent() {
            @Override public ChatTurn chat(ChatInput input) {
                var chat = channels.get(input.model() == null ? primary : input.model());
                if (chat == null) throw new IllegalArgumentException("Unsupported writing model");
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
        var identity = AgentDefinition.from(ReviewAgent.class);
        var review = settings(identity).agent(identity).workspace(Workspace.builder()
                .resource(Article.Access.class, c -> c.input(Article.Access.class))
                .install(ArticleModules.READ).install(factCheck).install(Workspace.skillLoader()).build()).build();
        return draft -> {
            try (var session = review.open(draft)) {
                var result = session.run("独立审稿并核对事实");
                return new ReviewAgent.ArticleReview(result.status(), result.message());
            }
        };
    }

    ApprovalAgent approvalAgent() {
        var identity = AgentDefinition.from(ApprovalAgent.class);
        var materials = Workspace.builder().install(ArticleModules.NO_TOOLS).resource("materials", ctx -> {
            var input = ctx.input(ApprovalAgent.Material.class);
            ctx.authorizingRequests(request -> input.canSend().getAsBoolean());
            ctx.data((snapshot, role, task) -> List.of(
                    Block.data("proposal/request", input.request(), 0, true),
                    Block.data("proposal/version", Integer.toString(input.version()), 0, true),
                    Block.data("proposal/before", input.before(), 0, true),
                    Block.data("proposal/after", input.after(), 0, true)));
        }).build();
        var approval = settings(identity).workspace(materials).agent(identity, (request, finish) ->
                finish.value(ApprovalAgent.Opinion.class).filter(ApprovalAgent.Opinion::valid).isPresent()).build();
        return input -> {
            try (var session = approval.open(input)) {
                var result = session.run("仅审核已委托的单处错字替换，是否符合用户要求？");
                return new ApprovalAgent.ReviewOutcome(result.status(), result.value(ApprovalAgent.Opinion.class));
            }
        };
    }
}
