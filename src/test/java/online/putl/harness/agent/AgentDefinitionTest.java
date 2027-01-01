package online.putl.harness.agent;

import online.putl.harness.Harness;
import online.putl.harness.HarnessRuntime;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentDefinitionTest {
    @Agent interface ArticleReviewAgent {}
    @Agent("article-review") interface Renamed {}
    @Agent("../writing") interface Invalid {}
    @Agent interface MissingAgent {}

    private static final AgentDefinition REVIEW = new AgentDefinition("article-review", "核对稿件中的事实，不修改原稿。");

    @Test void explicitNameAndConventionLoadTheSameTrustedPrompt() {
        assertEquals(REVIEW, AgentDefinition.from(ArticleReviewAgent.class));
        assertEquals(REVIEW, AgentDefinition.from(Renamed.class));
        assertFalse(REVIEW.toString().contains(REVIEW.prompt()));
    }

    @Test void badIdentityOrMissingPromptFailsBeforeOpening() {
        assertThrows(IllegalArgumentException.class, () -> AgentDefinition.from(getClass()));
        assertThrows(IllegalArgumentException.class, () -> AgentDefinition.from(Invalid.class));
        assertThrows(IllegalArgumentException.class, () -> AgentDefinition.from(MissingAgent.class));
        assertThrows(IllegalArgumentException.class, () -> new AgentDefinition("Bad", "prompt"));
        assertThrows(IllegalArgumentException.class, () -> new AgentDefinition("review", "  "));
    }

    private static Tool<Void> tool(String name) {
        return Tool.of(new Tool.Spec(name, "Read", Map.of()), i -> true, i -> "read");
    }

    @Test void stageUsesTheActualSessionToolsAndTheExistingView() {
        var workspace = Workspace.builder().tool(tool("static_read"))
                .resource("reader", c -> {
                    if (c.input(Boolean.class)) c.tool(tool("session_read"));
                    c.contribute(v -> v.disable("disabled"));
                }).build();
        var requests = new ArrayList<TurnRequest>();
        var builder = Harness.builder().tool(tool("disabled")).workspace(workspace)
                .decisions(r -> { requests.add(r); return new Decision.Finish("ok"); });
        var harness = builder.agent(AgentDefinition.from(ArticleReviewAgent.class)).build();
        builder.agent(new AgentDefinition("later", "changed"));
        for (boolean hasReader : List.of(true, false)) {
            try (var session = harness.conversation(hasReader)) {
                assertEquals(COMPLETED, session.prompt("review").result().status());
            }
        }
        assertEquals(List.of("session_read", "static_read"),
                requests.get(0).tools().stream().map(Tool.Spec::name).sorted().toList());
        assertEquals(List.of("static_read"), requests.get(1).tools().stream().map(Tool.Spec::name).toList());
        for (var request : requests) {
            assertEquals(REVIEW.name(), request.context().roleId());
            assertEquals(List.of(REVIEW.prompt()), request.messages().stream()
                    .filter(b -> b.source().equals("role")).map(b -> b.text()).toList());
        }
    }

    @Test void agentUsesStageAcceptanceAndDoesNotExposeRejectedValues() {
        var harness = Harness.builder().decisions(r -> new Decision.Finish("ok").withValue("invalid"))
                .agent(REVIEW, (request, finish) -> finish.value(Boolean.class).isPresent()).build();
        var result = harness.run("review").result();
        assertEquals(REJECTED, result.status());
        assertTrue(result.value(String.class).isEmpty());
    }

    @Test void customPlansAndAgentsAreExclusiveInEitherOrder() {
        var plan = HarnessRuntime.single();
        var builder = Harness.builder().decisions(r -> new Decision.Finish(r.context().roleId()));
        assertEquals("assistant", builder.runtime(plan).build().run("test").result().message());
        assertThrows(IllegalStateException.class, () -> builder.agent(REVIEW).build());
        assertThrows(IllegalStateException.class, () -> Harness.builder().decisions(r -> new Decision.Finish("ok"))
                .agent(REVIEW).runtime(plan).build());
    }
}
