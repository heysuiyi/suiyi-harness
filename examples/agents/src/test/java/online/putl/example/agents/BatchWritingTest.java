package online.putl.example.agents;

import online.putl.harness.approval.*;
import online.putl.harness.Role;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.client.*;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.tool.ExecutionMode;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static online.putl.example.agents.ApprovalAgent.Verdict.*;
import static online.putl.example.agents.DraftEdits.*;
import static online.putl.example.agents.DraftEdits.State.*;
import static online.putl.harness.approval.ApprovalDecision.*;
import static org.junit.jupiter.api.Assertions.*;

class BatchWritingTest {
    private static final String USER = "private-user";
    private static final class TestClock extends Clock {
        Instant now = Instant.EPOCH;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
    private final TestClock clock = new TestClock();
    private final Article spring = new Article("spring", USER, "以经放晴。");
    private final Article summer = new Article("summer", USER, "在接再厉。");
    private final Article autumn = new Article("autumn", USER, "做为作者。");
    private final DraftEdits service = new DraftEdits(clock, Map.of("a", spring, "b", summer, "c", autumn));
    private final Message message = service.open(USER, List.of("a", "b"), false);
    private final Fix delegated = fix(message, new Edit(0, "以经", "已经"));
    private final AtomicInteger writes = new AtomicInteger(), reviews = new AtomicInteger();

    private static Decision opinion(ApprovalAgent.Verdict value) {
        return new Decision.Finish("审核完成").withValue(new ApprovalAgent.Opinion(value, "校对"));
    }

    private BatchWritingExample app(DecisionSource reviewer) throws Exception {
        var agent = new AgentConfiguration(Map.of("approver", r -> {
            reviews.incrementAndGet();
            assertTrue(r.tools().isEmpty());
            assertTrue(r.observations().isEmpty());
            assertFalse(r.toString().contains(USER));
            assertFalse(r.toString().contains(message.id()));
            assertFalse(r.toString().contains("放晴"));
            assertTrue(r.messages().stream().noneMatch(b -> b.source().equals("@approval")));
            return reviewer.decide(r);
        })).approvalAgent();
        return new BatchWritingExample(service, agent, r -> {
            writes.incrementAndGet();
            assertFalse(r.toString().contains(USER));
            assertFalse(r.toString().contains(message.id()));
            return BatchWritingExample.write(r);
        });
    }

    private String pending(BatchWritingExample writer, Message m, String mode) {
        var result = writer.send(m, mode);
        assertEquals(RunResult.Status.NEEDS_INPUT, result.status());
        assertEquals(2, result.trace().size());
        return result.pauseReference().orElseThrow();
    }

    private String mixed() throws Exception {
        service.delegate(delegated, clock.instant().plusSeconds(100));
        var ref = pending(app(r -> opinion(PASS)), message, "agent-review");
        assertEquals(List.of(ALLOW, PENDING), service.entries(USER, ref).stream().map(Entry::decision).toList());
        assertEquals(1, reviews.get());
        assertEquals(2, writes.get());
        versions(1, 1, 1);
        return ref;
    }

    private void versions(int a, int b, int c) {
        assertEquals(a, spring.open(USER).original().version());
        assertEquals(b, summer.open(USER).original().version());
        assertEquals(c, autumn.open(USER).original().version());
    }

    @Test void partialSelectionWithAConflictAfterTheOriginalSessionHasClosed() throws Exception {
        var all = service.open(USER, List.of("a", "b", "c"), false);
        var ref = pending(app(r -> fail()), all, null);
        assertThrows(SecurityException.class, () -> service.confirm("other", ref, Set.of(0)));
        assertThrows(IllegalArgumentException.class, () -> service.confirm(USER, ref, Set.of(3)));
        versions(1, 1, 1);
        summer.apply(USER, summer.select(USER, 1, 0, 1, "在"), "另");
        var expected = List.of(SAVED, CONFLICT, DENIED);
        assertEquals(expected, service.confirm(USER, ref, Set.of(0, 1)));
        assertEquals(expected, service.confirm(USER, ref, Set.of(2)));
        assertEquals("另接再厉。", summer.open(USER).original().text());
        versions(2, 2, 1);
        assertEquals(2, writes.get());
        assertEquals(0, reviews.get());
    }

    @Test void cancelIncludesTheDelegatedItem() throws Exception {
        var ref = mixed();
        assertEquals(List.of(CANCELLED, CANCELLED), service.cancel(USER, ref));
        assertEquals(List.of(CANCELLED, CANCELLED), service.confirm(USER, ref, Set.of(1)));
        versions(1, 1, 1);
    }

    @Test void firstConfirmationOnlyFreezesTheSelection() throws Exception {
        var checked = service.open(USER, List.of("a", "b"), false, true);
        var ref = pending(app(r -> fail()), checked, "manual");
        assertThrows(IllegalStateException.class, () -> service.confirm(USER, ref, Set.of(1)));
        service.select(USER, ref, Set.of(1));
        service.select(USER, ref, Set.of(1));
        assertThrows(IllegalArgumentException.class, () -> service.confirm(USER, ref, Set.of(0, 1)));
        versions(1, 1, 1);
        assertEquals(List.of(DENIED, SAVED), service.confirm(USER, ref, Set.of(1)));
        versions(1, 2, 1);
    }

    @Test void revokeDelegatedItemBeforeConfirmingItsSibling() throws Exception {
        var ref = mixed();
        assertThrows(IllegalArgumentException.class, () -> service.confirm(USER, ref, Set.of(0)));
        service.revoke(delegated);
        assertEquals(List.of(DENIED, SAVED), service.confirm(USER, ref, Set.of(1)));
        versions(1, 2, 1);
    }

    @Test void simultaneousConfirmationsAndARepeatedRequestReturnTheSameReceipt() throws Exception {
        var ref = mixed();
        var barrier = new CyclicBarrier(2);
        Callable<List<State>> submit = () -> {
            barrier.await(5, SECONDS);
            return service.confirm(USER, ref, Set.of(1));
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var one = pool.submit(submit);
            var two = pool.submit(submit);
            assertEquals(List.of(SAVED, SAVED), one.get(5, SECONDS));
            assertEquals(one.get(), two.get(5, SECONDS));
            assertEquals(one.get(), service.confirm(USER, ref, Set.of(1)));
        } finally { pool.shutdownNow(); }
        versions(2, 2, 1);
        assertEquals(1, reviews.get());
        assertEquals(2, writes.get());
    }

    @Test void laterFullAccessCannotActivateAnOldDraftAndReadOnlyNeverWrites() throws Exception {
        var writer = app(r -> fail());
        var first = pending(writer, message, "manual");
        assertEquals(RunResult.Status.COMPLETED,
                writer.send(service.open(USER, List.of("a"), true), "full-access").status());
        versions(1, 1, 1);
        var result = writer.send(service.open(USER, List.of("c"), false), "full-access");
        assertTrue(result.pauseReference().isEmpty());
        assertEquals("本次已保存 1 篇", result.message());
        clock.now = clock.now.plusSeconds(301);
        assertEquals(List.of(EXPIRED, EXPIRED), service.confirm(USER, first, Set.of(0, 1)));
        versions(1, 1, 2);
        assertEquals(0, reviews.get());
    }

    @Test void invalidModeStopsAtProductEntryAndProducesNoUsage() throws Exception {
        var writer = app(r -> fail());
        assertThrows(IllegalArgumentException.class, () -> writer.send(message, "unavailable"));
        assertEquals(0, writes.get());
        assertEquals(0, reviews.get());
    }

    @Test void authorizedReviewerCanCommitWithoutAnyHandoffAndAnExplicitRejectionIsFinal() throws Exception {
        service.delegate(delegated, clock.instant().plusSeconds(30));
        var one = service.open(USER, List.of("a"), false);
        var denied = app(r -> opinion(REJECT)).send(one, "agent-review");
        assertTrue(denied.pauseReference().isEmpty());
        assertEquals("本次已保存 0 篇", denied.message());
        versions(1, 1, 1);
        var success = app(r -> opinion(PASS)).send(service.open(USER, List.of("a"), false), "agent-review");
        assertTrue(success.pauseReference().isEmpty());
        assertEquals("本次已保存 1 篇", success.message());
        versions(2, 1, 1);
        assertEquals(2, reviews.get());
    }

    @Test void unstructuredOpinionsAndAnUnavailableReviewerAreNotApprovals() throws Exception {
        service.delegate(delegated, clock.instant().plusSeconds(30));
        for (DecisionSource client : List.<DecisionSource>of(r -> new Decision.Finish("PASS"), r -> opinion(ASK_USER),
                r -> { throw new IllegalStateException("offline"); })) {
            var ref = pending(app(client), service.open(USER, List.of("a"), false), "agent-review");
            assertEquals(PENDING, service.entries(USER, ref).get(0).decision());
        }
        versions(1, 1, 1);
    }

    @Test void revocationDuringReviewPreventsLateApproval() throws Exception {
        service.delegate(delegated, clock.instant().plusSeconds(30));
        var result = app(r -> {
            spring.revokeEditing();
            return opinion(PASS);
        }).send(service.open(USER, List.of("a"), false), "agent-review");
        assertEquals("本次已保存 0 篇", result.message());
        versions(1, 1, 1);
    }

    @Test void cooperativeTimeoutDoesNotAcceptALatePass() {
        service.delegate(delegated, clock.instant().plusSeconds(30));
        var tool = new ApprovalTool("edit_draft", "Edit", RiskLevel.NORMAL, ExecutionMode.SERIAL);
        var call = new Tool.Invocation(new Role("writer", "", Set.of(tool.name())),
                new Tool.Call("edit", tool.name(), Map.of()), () -> false, Optional.empty());
        var item = ReviewSpec.of(RiskLevel.NORMAL).material((Fix f) -> f).item(0, tool, call, delegated);
        var request = new ApprovalRequest(List.of(item), () -> false);
        var expired = new AtomicBoolean();
        var policy = new AgentApproval(service, material -> {
            reviews.incrementAndGet();
            assertFalse(material.cancelled().getAsBoolean());
            expired.set(true);
            assertTrue(material.cancelled().getAsBoolean());
            return new ApprovalAgent.ReviewOutcome(RunResult.Status.COMPLETED,
                    Optional.of(new ApprovalAgent.Opinion(PASS, "late")));
        }, () -> expired::get);
        assertEquals(PENDING, request.verify(policy.review(request)).get(0).decision());
        assertEquals(1, reviews.get());
        versions(1, 1, 1);
    }
}
