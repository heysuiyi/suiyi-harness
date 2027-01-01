package online.putl.example.agents;

import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.core.RunResult;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static online.putl.example.agents.ProposalService.Status.*;
import static online.putl.example.agents.WritingAgent.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

class ProposalTest {
    private final Article article = new Article("42", "alice", "以经放晴。");
    private final ProposalService proposals = new ProposalService();

    private ChatService chat(DecisionSource model) throws Exception {
        var writer = new AgentConfiguration(Map.of("primary", model)).writingAgent(proposals);
        return new ChatService(writer, proposals);
    }

    @Test void manualByDefaultAndConcurrentConfirmationsReturnTheSameReceipt() throws Exception {
        var reply = chat(WritingExample::write).send(article.open("alice"), "改错", null);
        assertEquals(RunResult.Status.NEEDS_INPUT, reply.status());
        var op = reply.operation().orElseThrow();
        assertEquals(WAITING, op.status());
        assertTrue(op.savedVersion().isEmpty());
        assertEquals(1, article.open("alice").original().version());
        assertThrows(SecurityException.class, () -> proposals.confirm("bob", op.messageId(), op.reference(), true));
        assertThrows(SecurityException.class, () -> proposals.confirm("alice", "other", op.reference(), true));
        assertThrows(SecurityException.class, () -> proposals.confirm("alice", op.messageId(), "other", true));
        var retry = CompletableFuture.supplyAsync(() -> proposals.confirm("alice", op.messageId(), op.reference(), true));
        var receipt = proposals.confirm("alice", op.messageId(), op.reference(), true);
        assertEquals(SAVED, receipt.status());
        assertEquals(receipt, retry.get());
        assertEquals(2, receipt.savedVersion().orElseThrow());
        assertEquals(new Article.Snapshot(2, "已经放晴。"), article.open("alice").original());
        assertEquals(3, article.apply("alice", article.select("alice", 2, 2, 4, "放晴"), "天晴").orElseThrow());
        assertEquals(receipt, proposals.confirm("alice", op.messageId(), op.reference(), true));
    }

    @Test void clarificationOrReadOnlyCannotCreateAnAction() throws Exception {
        var ask = chat(r -> new Decision.Ask("哪一段？")).send(article.open("alice"), "改错", MANUAL);
        assertEquals(RunResult.Status.NEEDS_INPUT, ask.status());
        assertTrue(ask.operation().isEmpty());
        var readOnly = chat(r -> {
            assertTrue(r.tools().stream().noneMatch(t -> t.name().equals("propose_edit")));
            return WritingExample.write(r);
        }).send(article.open("alice"), "改错", READ_ONLY);
        assertTrue(readOnly.operation().isEmpty());
        assertEquals(1, article.open("alice").original().version());
    }

    @Test void cannotProposeWithoutReadingEvenIfTheModelKnowsTheText() throws Exception {
        var reply = chat(r -> WritingExample.use("propose_edit", Map.of())
                .withInput(new ProposalService.Edit(0, "以经", "已经"))).send(article.open("alice"), "改错", MANUAL);
        assertTrue(reply.operation().isEmpty());
    }

    @Test void manualRejectionRevocationAndVersionChangesAreFinal() throws Exception {
        var service = chat(WritingExample::write);
        var draft = article.open("alice");
        var denied = service.send(draft, "改错", MANUAL).operation().orElseThrow();
        assertEquals(DENIED, proposals.confirm("alice", denied.messageId(), denied.reference(), false).status());
        assertEquals(DENIED, proposals.confirm("alice", denied.messageId(), denied.reference(), true).status());
        var stale = service.send(draft, "改错", MANUAL).operation().orElseThrow();
        assertTrue(article.apply("alice", article.select("alice", 1, 2, 4, "放晴"), "天晴").isPresent());
        assertEquals(STALE, proposals.confirm("alice", stale.messageId(), stale.reference(), true).status());
        var revoked = service.send(article.open("alice"), "改错", MANUAL).operation().orElseThrow();
        article.revokeEditing();
        assertEquals(STALE, proposals.confirm("alice", revoked.messageId(), revoked.reference(), true).status());
        assertEquals(2, article.open("alice").original().version());
    }
}
