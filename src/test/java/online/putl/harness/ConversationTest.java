package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunCall;
import online.putl.harness.core.RunResult;
import online.putl.harness.model.*;
import online.putl.harness.model.content.*;
import online.putl.harness.model.event.ModelEvent;
import online.putl.harness.model.message.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class ConversationTest {
    private static final Tool.Spec READ = new Tool.Spec("read", "Read a draft", Map.of("id", "Draft id"));

    private static ToolCallBlock read(String call, String id) {
        return new ToolCallBlock(call, "read", JsonObject.of(Map.of("id", id)));
    }

    private static AssistantMessage use(AssistantBlock... blocks) {
        return new AssistantMessage(List.of(blocks), StopReason.TOOL_USE);
    }

    private static List<Message> dialogue(ModelRequest request) {
        return request.messages().stream().filter(m -> !(m instanceof SystemMessage)).toList();
    }

    @Test void memoryStorePreservesSnapshotsAndFencesClosedOrOutdatedWriters() {
        var store = ConversationStore.memory();
        var original = store.load();
        var first = store.acquire();
        var question = ConversationStore.Change.append(List.of(UserMessage.text("check")));
        try (first) {
            first.commit(original.version(), question);
            assertThrows(ConcurrentModificationException.class, () -> first.commit(original.version(), question));
            assertThrows(IllegalStateException.class, store::acquire);
        }
        var submitted = store.load();
        try (var second = store.acquire()) {
            assertThrows(IllegalStateException.class, () -> first.commit(submitted.version(), question));
            second.commit(submitted.version(), ConversationStore.Change.append(List.of(AssistantMessage.text("ok"))));
        }
        assertTrue(original.messages().isEmpty());
        assertEquals(question.messages(), submitted.messages());
        assertEquals(2, store.load().messages().size());
        assertEquals(2, store.load().version());
    }

    @Test void fullExchangeSurvivesReopeningWithoutReplayingWorkspaceOrReexecutingTools() {
        var requests = new ArrayList<ModelRequest>();
        var executionIds = new HashSet<String>();
        var transcript = ConversationStore.memory();
        var route = new ModelRef("local", "drafts");
        var first = use(new ReasoningSummaryBlock("summary"), TextBlock.of("looking"), read("1", "a"));
        var second = use(read("1", "b"));
        var answer = AssistantMessage.text("done");
        var model = ModelClient.of(route, (request, output) -> {
            requests.add(request);
            assertEquals(route, request.model().orElseThrow());
            assertEquals(List.of("id"), request.tools().get(0).parameters().get("required"));
            return switch (requests.size()) {
                case 1 -> first;
                case 2 -> second;
                case 3 -> { output.text("do"); output.text("ne"); yield answer; }
                default -> AssistantMessage.text("next");
            };
        });
        var harness = Harness.builder().model(model)
                .tool(Tool.of(READ, i -> true, i -> {
                    assertTrue(executionIds.add(i.call().id()));
                    return "draft-" + i.call().arguments().get("id");
                })).build();
        var events = new ArrayList<RunCall.Event>();
        var text = new StringBuilder();
        var expected = List.<Message>of(UserMessage.text("compare"), first,
                ToolResultMessage.success(first.toolCalls().get(0), "draft-a"), second,
                ToolResultMessage.success(second.toolCalls().get(0), "draft-b"), answer);
        try (var chat = harness.conversation(transcript)) {
            var call = chat.prompt("compare").onEvent(events::add).onText(text::append);
            assertTrue(requests.isEmpty());
            var result = call.result();
            assertEquals(COMPLETED, result.status());
            assertSame(result, call.result());
            assertSame(result, assertInstanceOf(RunCall.Completed.class, events.get(events.size() - 1)).result());
            assertEquals("done", text.toString());
            assertEquals(expected, result.messages());
            assertEquals(expected, chat.messages());
            assertEquals(expected.subList(0, 5), dialogue(requests.get(2)));
            assertSame(first, dialogue(requests.get(2)).get(1));
            assertThrows(UnsupportedOperationException.class, chat.messages()::clear);
        }
        try (var chat = harness.conversation(transcript)) {
            var result = chat.prompt("continue").result();
            assertEquals(2, result.messages().size());
            assertEquals(expected, dialogue(requests.get(3)).subList(0, 6));
            assertEquals(8, chat.messages().size());
        }
        assertEquals(2, executionIds.size());
        assertEquals("next", harness.run("fresh").result().message());
        assertEquals(List.of(UserMessage.text("fresh")), dialogue(requests.get(4)));
    }

    @Test void checksSeeTheExactOutboundInputAndCanVetoResendingPriorContent() {
        var authorized = new AtomicReference<ModelRequest>();
        var estimated = new AtomicReference<ModelRequest>();
        var attempts = new AtomicInteger();
        var client = ModelClient.of(input -> {
            assertSame(authorized.get(), input);
            assertSame(estimated.get(), input);
            attempts.incrementAndGet();
            return AssistantMessage.text("private");
        });
        var harness = Harness.builder().model(client).workspace(ctx -> ctx.authorizingRequests(turn -> {
            var input = turn.modelInput().orElseThrow();
            authorized.set(input);
            return !input.messages().contains(AssistantMessage.text("private"));
        })).requestBudget(100, 5, turn -> {
            estimated.set(turn.modelInput().orElseThrow());
            return 10;
        }).build();
        try (var chat = harness.conversation()) {
            assertEquals(COMPLETED, chat.prompt("first").result().status());
            assertEquals(DENIED, chat.prompt("again").result().status());
            assertEquals(1, attempts.get());
            assertEquals(2, chat.messages().size());
        }
    }

    @Test void noPartialOrMalformedBatchCanStartAnyHandler() {
        var valid = read("ok", "a");
        var malformed = ToolCallBlock.invalid("bad", "read", "bad JSON");
        var number = new ToolCallBlock("bad", "read", JsonObject.of(Map.of("id", 3)));
        for (var reply : List.of(new AssistantMessage(List.of(valid), StopReason.LENGTH),
                new AssistantMessage(List.of(valid), StopReason.ERROR),
                new AssistantMessage(List.of(valid), StopReason.ABORTED), use(valid, malformed), use(valid, number))) {
            var count = new AtomicInteger();
            var app = Harness.builder().maxCallsPerTurn(2).tool(Tool.of(READ, i -> fail(), i -> fail()), SERIAL)
                    .model(ModelClient.of((request, output) -> {
                        if (count.incrementAndGet() == 1) {
                            output.emit(new ModelEvent.ToolArgumentsDelta(0, "{}"));
                            return reply;
                        }
                        assertEquals(List.of(UserMessage.text("retry")), dialogue(request));
                        return AssistantMessage.text("ok");
                    })).build();
            try (var chat = app.conversation()) {
                var result = chat.prompt("compare").result();
                assertEquals(switch (reply.stopReason()) {
                    case ERROR -> MODEL_FAILED;
                    case ABORTED -> CANCELLED;
                    case LENGTH -> TRUNCATED;
                    default -> REJECTED;
                }, result.status());
                assertSame(reply, result.messages().get(1));
                assertEquals(COMPLETED, chat.prompt("retry").result().status());
                assertEquals(4, chat.messages().size());
            }
        }
    }

    @Test void modelMayRecoverFromDeniedAndInvalidCallsInTheOriginalOrder() {
        var first = use(read("1", "a"), read("2", "b"), new ToolCallBlock("3", "read", JsonObject.empty()));
        var requests = new ArrayList<ModelRequest>();
        var harness = Harness.builder().maxCallsPerTurn(3).maxConcurrency(2)
                .tool(Tool.of(READ, i -> i.call().arguments().get("id").equals("a"), i -> "draft"), PARALLEL)
                .model(ModelClient.of(r -> {
                    requests.add(r);
                    return requests.size() == 1 ? first : AssistantMessage.text("one available");
                })).build();
        var result = harness.run("read").result();
        assertEquals(COMPLETED, result.status());
        var results = dialogue(requests.get(1)).stream().filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast).toList();
        assertEquals(List.of("1", "2", "3"), results.stream().map(ToolResultMessage::toolCallId).toList());
        assertEquals(List.of(false, true, true), results.stream().map(ToolResultMessage::isError).toList());
        assertEquals(Observation.Status.INVALID_ARGUMENTS, result.observations().get(2).status());
    }

    @Test void onlyAdmittedModelCallsCanProjectArgumentsAndPinnedTargetsForReview() {
        var spec = ReviewSpec.of(RiskLevel.HIGH).callMaterial(i ->
                i.target().orElseThrow() + "/" + i.call().arguments().get("id"));
        var harness = Harness.builder().workspace(c -> c.contribute(v -> v.target("read", "book")))
                .tool(Tool.of(READ, i -> "a".equals(i.call().arguments().get("id")), i -> "draft"), SERIAL, spec)
                .maxCallsPerTurn(2).approvalMode("review", "Review", "Check material", r -> {
                    assertEquals(1, r.items().size());
                    assertEquals("book/a", r.items().get(0).material(String.class).orElseThrow());
                    return r.decide(item -> ApprovalDecision.ALLOW);
                }).defaultApproval("review")
                .model(ModelClient.of(request -> dialogue(request).size() == 1
                        ? use(read("1", "a"), read("2", "b")) : AssistantMessage.text("ok"))).build();
        var result = harness.run("review").result();
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(Observation.Status.SUCCESS, Observation.Status.DENIED),
                result.observations().stream().map(Observation::status).toList());
    }

    @Test void approvalDefersExactlyOnceAndBlocksNewPromptsUntilSettled() {
        var pending = new ArrayList<PendingBatch>();
        var receipt = new Communication() {
            @Override public Optional<String> deferTools(PendingBatch batch) {
                pending.add(batch);
                return Optional.of("receipt");
            }
        };
        var model = ModelClient.of(request -> {
            if (pending.isEmpty()) return use(read("1", "a"));
            var first = read("1", "a");
            assertEquals(List.of(UserMessage.text("review"), use(first), ToolResultMessage.error(first, "declined"),
                    UserMessage.text("check")), dialogue(request));
            return AssistantMessage.text("waiting");
        });
        var harness = Harness.builder().standardApprovals().model(model).workspace(ctx -> ctx.communication(receipt))
                .tool(Tool.of(READ, i -> true, i -> fail()), SERIAL, ReviewSpec.of(RiskLevel.HIGH)).build();
        try (var chat = harness.conversation()) {
            var call = chat.prompt("review").approvalMode("manual");
            assertEquals(NEEDS_INPUT, call.result().status());
            assertEquals("receipt", call.result().pauseReference().orElseThrow());
            assertEquals(1, pending.size());
            assertNotEquals("1", pending.get(0).items().get(0).command().orElseThrow().call().id());
            assertEquals(2, chat.messages().size());
            assertThrows(IllegalStateException.class, () -> chat.prompt("check").result());
            chat.recordToolResults("receipt", List.of(ToolOutcome.denied(0, "declined")));
            assertEquals("waiting", chat.prompt("check").result().message());
            assertThrows(IllegalStateException.class, () -> chat.resume("receipt").result());
        }
    }

    @Test void cancellationReachesActiveGenerationAndReleasesTheConversation() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new AtomicInteger();
        var model = ModelClient.of((request, output) -> {
            if (entered.getCount() == 0) return AssistantMessage.text("ready");
            output.onCancel(release::countDown);
            entered.countDown();
            release.await();
            return use(read("1", "a"));
        });
        var harness = Harness.builder().model(model).workspace(ctx -> ctx.own(closed::incrementAndGet))
                .tool(Tool.of(READ, i -> fail(), i -> fail())).build();
        var unused = harness.run("unused");
        unused.cancel();
        assertThrows(CancellationException.class, unused::result);
        assertEquals(0, closed.get());
        try (var chat = harness.conversation()) {
            var call = chat.prompt("go");
            var worker = CompletableFuture.supplyAsync(() -> assertThrows(CancellationException.class, call::result));
            try {
                entered.await();
                call.cancel();
                assertSame(worker.get(), assertThrows(CancellationException.class, call::result));
            } finally {
                release.countDown();
            }
            assertEquals(List.of(UserMessage.text("go")), chat.messages());
            assertEquals("ready", chat.prompt("retry").result().message());
        }
        assertEquals(1, closed.get());
    }

    @Test void modelAndHostSourcesAreExclusiveAndWorkflowStagesStayIsolated() {
        var inputs = new ArrayList<ModelRequest>();
        var model = ModelClient.of(request -> {
            inputs.add(request);
            return AssistantMessage.text("private");
        });
        assertThrows(IllegalStateException.class, () -> Harness.builder().model(model)
                .decisions(r -> new Decision.Finish("unused")).build());
        var harness = Harness.builder().model(model).runtime(HarnessRuntime.sequence(
                new Role("draft", "write", Set.of()), new Role("review", "review", Set.of()))).build();
        try (var chat = harness.conversation()) {
            for (int i = 0; i < 2; i++) {
                var result = chat.prompt("go").result();
                assertEquals(4, result.messages().size());
            }
            assertEquals(8, chat.messages().size());
            for (var request : inputs) assertEquals(List.of(UserMessage.text("go")), dialogue(request));
        }
    }

    @Test void exhaustedToolBudgetHidesDefinitionsButKeepsTheCompletedExchange() {
        var first = use(read("1", "a"));
        var app = Harness.builder().maxToolCalls(1).tool(Tool.of(READ, i -> true, i -> "draft"))
                .model(ModelClient.of(request -> {
                    if (dialogue(request).size() == 1) {
                        assertEquals(1, request.tools().size());
                        return first;
                    }
                    assertTrue(request.tools().isEmpty());
                    assertEquals(List.of(UserMessage.text("go"), first,
                            ToolResultMessage.success(first.toolCalls().get(0), "draft")), dialogue(request));
                    return AssistantMessage.text("done");
                })).build();
        assertEquals(COMPLETED, app.run("go").result().status());
    }

    @Test void aDisconnectedSubscriberCannotLoseOtherCompletedToolResults() {
        var writes = new AtomicInteger();
        var app = Harness.builder().maxCallsPerTurn(2)
                .tool(Tool.of(READ, i -> true, i -> "value-" + writes.incrementAndGet()), SERIAL)
                .model(ModelClient.of(r -> use(read("1", "a"), read("2", "b")))).build();
        try (var chat = app.conversation()) {
            var call = chat.prompt("compare").onEvent(event -> {
                if (event instanceof RunCall.MessageAdded added && added.message() instanceof ToolResultMessage) {
                    throw new IllegalStateException("offline");
                }
            });
            assertThrows(IllegalStateException.class, call::result);
            assertThrows(IllegalStateException.class, call::result);
            assertEquals(2, writes.get());
            assertEquals(4, chat.messages().size());
            assertEquals(call.messages(), chat.messages());
            assertEquals("2", assertInstanceOf(ToolResultMessage.class, chat.messages().get(3)).toolCallId());
        }
    }

    @Test void selectsRecentCompletePromptsWithoutChangingStoredMessages() {
        var store = ConversationStore.memory();
        var older = List.<Message>of(UserMessage.text("before"), use(read("id", "private")),
                ToolResultMessage.success(read("id", "private"), "x".repeat(200)), AssistantMessage.text("done"));
        try (var writer = store.acquire()) {
            writer.commit(0, ConversationStore.Change.append(older));
            writer.commit(1, ConversationStore.Change.append(List.of(UserMessage.text("recent"), AssistantMessage.text("ok"))));
        }
        var model = ModelClient.of(request -> {
            assertEquals(List.of(UserMessage.text("recent"), AssistantMessage.text("ok"), UserMessage.text("now")),
                    dialogue(request));
            return AssistantMessage.text("after");
        });
        try (var chat = Harness.builder().contextBudget(80).model(model).build().conversation(store)) {
            assertEquals(COMPLETED, chat.prompt("now").result().status());
            assertEquals(older, chat.messages().subList(0, 4));
        }
    }

    @Test void aLateTransportFailureKeepsPreviousToolsButCannotStartAnotherOne() {
        var client = ModelClient.of((request, output) -> {
            if (dialogue(request).size() == 1) return use(read("1", "a"));
            output.text("preview");
            throw new java.io.IOException("disconnected");
        });
        var reads = new AtomicInteger();
        var harness = Harness.builder().model(client).tool(Tool.of(READ, i -> true, i -> {
            reads.incrementAndGet();
            return "draft";
        })).build();
        var call = harness.run("check");
        var result = call.result();
        assertEquals(MODEL_FAILED, result.status());
        assertEquals(1, reads.get());
        assertSame(result, call.result());
        assertEquals(3, result.messages().size());
        assertInstanceOf(ToolResultMessage.class, result.messages().get(2));
        assertInstanceOf(ModelException.class, result.failure().orElseThrow().cause().orElseThrow());
    }
}
