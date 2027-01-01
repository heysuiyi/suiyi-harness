package online.putl.example.agents;

import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.client.TurnRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.example.agents.ApprovalAgent.Verdict.*;
import static online.putl.example.agents.ProposalService.Status.*;
import static online.putl.example.agents.WritingAgent.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

class AssistedTest {
    private final Article article = new Article("draft-secret", "alice", "以经放晴。其余内容保密。");
    private final Article.Access draft = article.open("alice");
    private final ProposalService.Edit edit = new ProposalService.Edit(0, "以经", "已经");
    private final ProposalService.Delegation grant = new ProposalService.Delegation(draft, edit, Instant.MAX);

    private static Decision.Finish opinion(ApprovalAgent.Verdict verdict) {
        return new Decision.Finish("审核完成").withValue(new ApprovalAgent.Opinion(verdict, "审核依据"));
    }

    private ChatService chat(DecisionSource approval) throws Exception {
        var config = new AgentConfiguration(Map.of("primary", WritingExample::write, "approver", approval));
        var proposals = new ProposalService(config.approvalAgent(), grant);
        return new ChatService(config.writingAgent(proposals), proposals);
    }

    @Test void onlyTheEligibleProposalIsReviewedAndOnlyItsStatusReturnsToChat() throws Exception {
        var calls = new ArrayList<TurnRequest>();
        var chat = chat(r -> { calls.add(r); return opinion(PASS); });
        assertTrue(chat.send(draft, "建议", ASSISTED).operation().isEmpty());
        assertTrue(chat.send(draft, "改错", READ_ONLY).operation().isEmpty());
        assertEquals(WAITING, chat.send(draft, "改错", MANUAL).operation().orElseThrow().status());
        var other = new Article("other", "alice", "以经放晴。");
        assertEquals(WAITING, chat.send(other.open("alice"), "改错", ASSISTED).operation().orElseThrow().status());
        assertTrue(calls.isEmpty());

        var reply = chat.send(draft, "改错", ASSISTED);
        var op = reply.operation().orElseThrow();
        assertEquals(SAVED, op.status());
        assertEquals(2, op.savedVersion().orElseThrow());
        assertEquals(ProposalService.Reviewer.ASSISTANT, op.reviewer());
        assertEquals("审核依据", op.reason());
        assertFalse(reply.answer().contains("审核完成"));
        assertEquals(op, chat.proposals().route("alice", op.messageId(), op.reference()));
        assertEquals(1, calls.size());
        var material = calls.get(0).toString();
        for (var secret : new String[]{"draft-secret", "其余内容保密", "alice", op.messageId(), op.reference(), "read_draft"}) {
            assertFalse(material.contains(secret));
        }
        assertTrue(material.contains("以经") && material.contains("已经"));
        assertEquals(new Article.Snapshot(2, "已经放晴。其余内容保密。"), article.open("alice").original());
    }

    @Test void expiredDelegationAndBusinessRestrictionsCannotBeBypassedByMessageMode() {
        var input = new WritingAgent.ChatInput(draft, "改错", false, ASSISTED);
        var rewrite = new ProposalService.Edit(0, "以经", "不可能");
        for (var change : new ProposalService.Edit[]{edit, rewrite}) {
            var expires = change == edit ? Instant.EPOCH : Instant.MAX;
            var service = new ProposalService(material -> fail(),
                    new ProposalService.Delegation(draft, change, expires));
            var ref = service.create(input, change).orElseThrow();
            assertEquals(WAITING, service.route("alice", input.messageId(), ref).status());
        }
        assertTrue(draft.current());
    }

    @Test void refusalIsFinalAndUncertainOrInvalidDecisionsReturnToTheAuthor() throws Exception {
        var chat = chat(r -> opinion(REJECT));
        var denied = chat.send(draft, "改错", ASSISTED).operation().orElseThrow();
        assertEquals(DENIED, chat.proposals().confirm("alice", denied.messageId(), denied.reference(), true).status());
        for (var model : new DecisionSource[]{r -> opinion(ASK_USER), r -> new Decision.Finish("PASS"),
                r -> new Decision.Ask("请审批"), r -> { throw new IllegalStateException("offline"); }}) {
            var op = chat(model).send(draft, "改错", ASSISTED).operation().orElseThrow();
            assertEquals(WAITING, op.status());
        }
        assertTrue(draft.current());
    }

    @Test void concurrentRoutesDoNotReviewTwiceAndLatePassCannotOverrideAuthor() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CompletableFuture<Decision>();
        var count = new AtomicInteger();
        var service = chat(r -> {
            count.incrementAndGet();
            entered.countDown();
            return resume.orTimeout(10, TimeUnit.SECONDS).join();
        }).proposals();
        var input = new WritingAgent.ChatInput(draft, "改错", false, ASSISTED);
        var id = input.messageId();
        var ref = service.create(input, edit).orElseThrow();
        var running = CompletableFuture.supplyAsync(() -> service.route("alice", id, ref));
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertEquals(REVIEWING, service.route("alice", id, ref).status());
            assertEquals(WAITING, service.timeout("alice", id, ref).status());
            assertEquals(DENIED, service.confirm("alice", id, ref, false).status());
        } finally {
            resume.complete(opinion(PASS));
        }
        assertEquals(DENIED, running.get(10, TimeUnit.SECONDS).status());
        assertEquals(1, count.get());
        assertTrue(draft.current());
    }

    @Test void cancellationAndRevocationDuringReviewStopTheWrite() throws Exception {
        var input = new WritingAgent.ChatInput(draft, "改错", false, ASSISTED);
        var service = new ProposalService(material -> { throw new java.util.concurrent.CancellationException(); }, grant);
        var ref = service.create(input, edit).orElseThrow();
        assertEquals(CANCELLED, service.route("alice", input.messageId(), ref).status());
        var manual = chat(r -> fail()).proposals();
        var cancelled = manual.create(input, edit).orElseThrow();
        assertEquals(CANCELLED, manual.cancel("alice", input.messageId(), cancelled).status());
        assertEquals(CANCELLED, manual.route("alice", input.messageId(), cancelled).status());
        var op = chat(r -> { grant.revoke(); return opinion(PASS); })
                .send(draft, "改错", ASSISTED).operation().orElseThrow();
        assertEquals(STALE, op.status());
        assertTrue(draft.current());
    }
}
