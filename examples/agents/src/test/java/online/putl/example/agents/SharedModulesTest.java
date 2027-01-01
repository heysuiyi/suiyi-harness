package online.putl.example.agents;

import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class SharedModulesTest {
    private static Set<String> tools(TurnRequest r) {
        return r.tools().stream().map(Tool.Spec::name).collect(Collectors.toSet());
    }

    private static boolean checking(TurnRequest r) {
        return r.messages().stream().anyMatch(b -> b.source().equals("@rule/agent/skill/fact-check"));
    }

    @Test void channelSelectionIsPerMessageAndCannotSelectAnotherAgentsModel() throws Exception {
        var config = new AgentConfiguration(Map.of(
                "primary", r -> new Decision.Finish(r.context().roleId() + "/normal"),
                "concise", r -> new Decision.Finish(r.context().roleId() + "/brief"),
                "approver", r -> fail()));
        var proposals = new ProposalService();
        var chat = new ChatService(config.writingAgent(proposals), proposals);
        var draft = new Article("a", "alice", "text").open("alice");
        assertEquals("writing/normal", chat.send(draft, "q", null).answer());
        assertEquals("writing/brief", chat.send(draft, "q", null, "concise").answer());
        assertThrows(IllegalArgumentException.class, () -> chat.send(draft, "q", null, "approver"));
        assertEquals("writing/normal", chat.send(draft, "q", null).answer());
    }

    @Test void sharedReadAndSearchUseSeparateDraftsAndDifferentActivationPolicies() throws Exception {
        var chat = new ArrayList<TurnRequest>();
        var review = new ArrayList<TurnRequest>();
        var config = new AgentConfiguration(Map.of(
                "primary", r -> { chat.add(r); return WritingExample.write(r); },
                "reviewer", r -> { review.add(r); return WritingExample.review(r); }));
        var a = new Article("a", "alice", "first article");
        var b = new Article("b", "bob", "second article");
        assertThrows(SecurityException.class, () -> a.open("bob"));
        var writer = config.writingAgent(new ProposalService());
        assertEquals(COMPLETED, writer.chat(new WritingAgent.ChatInput(a.open("alice"), "review", true, null)).status());
        assertEquals(COMPLETED, config.reviewAgent().review(b.open("bob")).status());
        assertEquals(COMPLETED, writer.chat(new WritingAgent.ChatInput(a.open("alice"), "ask", false, null)).status());
        assertEquals(4, chat.size());
        assertEquals(4, review.size());
        assertTrue(chat.stream().allMatch(r -> r.context().roleId().equals("writing")));
        assertTrue(review.stream().allMatch(r -> r.context().roleId().equals("review")));
        assertEquals(Set.of("read_draft", "search"), tools(chat.get(0)));
        assertEquals(Set.of("read_draft", "search", "load_skill"), tools(review.get(0)));
        assertTrue(checking(chat.get(0)));
        assertFalse(checking(chat.get(2)));
        assertFalse(checking(review.get(0)));
        assertTrue(checking(review.get(1)));
        assertEquals("first article", chat.get(1).observations().get(0).text());
        assertEquals("second article", review.get(2).observations().get(1).text());
    }

    @Test void revokedSharingPreventsTheNextRequestEvenWithReadHistory() throws Exception {
        var article = new Article("a", "alice", "private");
        DecisionSource model = r -> {
            assertEquals(1, r.turn());
            article.sharing = false;
            return WritingExample.use("read_draft", Map.of());
        };
        var writer = new AgentConfiguration(Map.of("primary", model)).writingAgent(new ProposalService());
        assertEquals(DENIED, writer.chat(new WritingAgent.ChatInput(article.open("alice"), "ask", false, null)).status());
    }
}
