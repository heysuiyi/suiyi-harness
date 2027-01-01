package online.putl.harness;

import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.agent.Skill;
import online.putl.harness.approval.*;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunCall;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.ModelRequest;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static online.putl.harness.approval.RiskLevel.*;
import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.SERIAL;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(8)
class ConversationResumeTest {
    private static final Tool.Spec EDIT = new Tool.Spec("edit", "Update", Map.of("text", "Replacement"));
    private static final Tool.Spec READ = new Tool.Spec("read", "Read", Map.of());
    private static final ToolCallBlock EDIT_A = edit("same", "a");
    private static final ToolCallBlock READ_A = new ToolCallBlock("same", "read", JsonObject.of(Map.of()));
    private static final ToolOutcome SAVED = ToolOutcome.success(0, "version 2");
    private final ConversationStore store = ConversationStore.memory();
    private final List<PendingBatch> pending = new ArrayList<>();
    private final AtomicInteger reads = new AtomicInteger();
    private final Communication channel = new Communication() {
        @Override public Optional<String> deferTools(PendingBatch batch) {
            pending.add(batch);
            return Optional.of("ref" + pending.size());
        }
    };

    private static ToolCallBlock edit(String id, String text) {
        return new ToolCallBlock(id, "edit", JsonObject.of(Map.of("text", text)));
    }

    private static AssistantMessage use(AssistantBlock... blocks) {
        return new AssistantMessage(List.of(blocks), StopReason.TOOL_USE);
    }

    private static List<Message> dialogue(ModelRequest request) {
        return request.messages().stream().filter(m -> !(m instanceof SystemMessage)).toList();
    }

    private Harness.Builder writer() {
        return Harness.builder().workspace(c -> c.communication(channel)).standardApprovals()
                .maxTurns(6).maxCallsPerTurn(4).maxToolCalls(8)
                .tool(Tool.of(EDIT, i -> !i.call().arguments().get("text").equals("blocked"),
                        i -> fail("The host owns deferred writes")), SERIAL, ReviewSpec.of(HIGH))
                .tool(Tool.of(READ, i -> true, i -> "draft " + reads.incrementAndGet()), SERIAL, ReviewSpec.of(LOW));
    }

    @Test void reopenedCallStartsAfterResultsPreservesProviderIdsAndStreamsOnlyNewMessages() {
        var first = use(READ_A);
        var proposal = use(TextBlock.of("change"), EDIT_A);
        var answer = AssistantMessage.text("saved");
        var requests = new ArrayList<ModelRequest>();
        var app = writer().maxToolCalls(3).model(ModelClient.of((request, output) -> {
            requests.add(request);
            return switch (requests.size()) {
                case 1 -> first;
                case 2 -> proposal;
                case 3 -> use(READ_A);
                case 4 -> { output.text("saved"); yield answer; }
                default -> fail("duplicate model decision");
            };
        })).build();
        try (var chat = app.conversation(store)) {
            var result = chat.prompt("fix").result();
            assertEquals(NEEDS_INPUT, result.status());
            assertEquals("ref1", result.pauseReference().orElseThrow());
            assertEquals(1, reads.get());
            assertEquals(4, result.messages().size());
        }
        try (var chat = app.conversation(store)) {
            assertThrows(IllegalStateException.class, () -> chat.resume("ref1").result());
            assertThrows(IllegalStateException.class, () -> chat.recordToolResults("wrong", List.of(SAVED)));
            chat.recordToolResults("ref1", List.of(SAVED));
            chat.recordToolResults("ref1", List.of(SAVED));
            assertEquals(2, requests.size());
            assertEquals(5, chat.messages().size());
        }
        try (var chat = app.conversation(store)) {
            var original = chat.messages();
            var expected = ToolResultMessage.success(EDIT_A, "version 2");
            assertEquals(List.of(UserMessage.text("fix"), first, ToolResultMessage.success(READ_A, "draft 1"),
                    proposal, expected), original);
            var added = new ArrayList<Message>();
            var text = new StringBuilder();
            var call = chat.resume("ref1").onText(text::append).onEvent(event -> {
                if (event instanceof RunCall.MessageAdded e) added.add(e.message());
            });
            assertEquals(2, requests.size());
            var result = call.result();
            assertSame(result, call.result());
            assertEquals(COMPLETED, result.status());
            assertEquals("saved", text.toString());
            assertEquals(original, dialogue(requests.get(2)));
            assertTrue(requests.get(3).tools().isEmpty());
            assertEquals(2, reads.get());
            assertEquals(List.of(use(READ_A), ToolResultMessage.success(READ_A, "draft 2"), answer), added);
            assertEquals(added, result.messages());
            assertEquals(8, chat.messages().size());
            assertThrows(IllegalStateException.class, () -> chat.resume("ref1").result());
            chat.recordToolResults("ref1", List.of(SAVED));
            assertEquals(8, chat.messages().size());
        }
    }

    @Test void mixedBatchDefersEvenAllowedCallsAndPublishesEachPositionExactlyOnce() {
        var blocked = edit("no", "blocked");
        var other = edit("other", "c");
        var readCall = new ToolCallBlock("read-2", "read", JsonObject.empty());
        var proposal = use(EDIT_A, blocked, readCall, other);
        var second = new AtomicReference<ModelRequest>();
        var app = writer().model(ModelClient.of(request -> {
            if (pending.isEmpty()) return proposal;
            second.set(request);
            return AssistantMessage.text("finished");
        })).build();
        try (var chat = app.conversation(store)) {
            var result = chat.prompt("batch").result();
            assertEquals(NEEDS_INPUT, result.status());
            assertEquals(List.of(UserMessage.text("batch"), proposal), result.messages());
            assertEquals(0, reads.get());
            assertEquals(1, result.observations().size());
            var read = ToolOutcome.success(2, "recorded read");
            var denied = ToolOutcome.denied(3, "expired");
            assertThrows(IllegalArgumentException.class, () -> chat.recordToolResults("ref1", List.of(SAVED, read)));
            assertThrows(IllegalArgumentException.class, () -> chat.recordToolResults("ref1", List.of(SAVED, read, read)));
            assertThrows(IllegalArgumentException.class, () -> chat.recordToolResults("ref1",
                    List.of(SAVED, read, denied, ToolOutcome.success(1, "bypass"))));
            assertEquals(2, chat.messages().size());
            chat.recordToolResults("ref1", List.of(denied, read, SAVED));
            chat.recordToolResults("ref1", List.of(SAVED, read, denied));
            assertThrows(IllegalStateException.class, () -> chat.recordToolResults("ref1",
                    List.of(ToolOutcome.denied(0, "different"), read, denied)));
            var complete = chat.messages();
            assertEquals(6, complete.size());
            assertEquals(ToolResultMessage.success(EDIT_A, "version 2"), complete.get(2));
            assertEquals(ToolResultMessage.error(blocked, result.observations().get(0).text()), complete.get(3));
            assertEquals(ToolResultMessage.success(readCall, "recorded read"), complete.get(4));
            assertEquals(ToolResultMessage.error(other, "expired"), complete.get(5));
            assertEquals(COMPLETED, chat.resume("ref1").result().status());
            assertEquals(complete, dialogue(second.get()));
            assertEquals(0, reads.get());
        }
    }

    @Test void subsequentApprovalIsANewBarrierAndDoesNotRefreshBudgetsOrMode() {
        var calls = new AtomicInteger();
        var app = writer().maxTurns(3).maxToolCalls(2).model(ModelClient.of(request -> {
            if (calls.incrementAndGet() <= 2) return use(EDIT_A);
            assertTrue(request.tools().isEmpty());
            assertEquals(5, dialogue(request).size());
            return AssistantMessage.text("ok");
        })).build();
        try (var chat = app.conversation(store)) {
            assertEquals(NEEDS_INPUT, chat.prompt("twice").result().status());
            chat.recordToolResults("ref1", List.of(SAVED));
            assertThrows(IllegalStateException.class, () -> chat.resume("ref1").approvalMode("full-access").result());
            var second = chat.resume("ref1").result();
            assertEquals("ref2", second.pauseReference().orElseThrow());
            assertThrows(IllegalStateException.class, () -> chat.resume("ref1").result());
            chat.recordToolResults("ref2", List.of(ToolOutcome.denied(0, "declined")));
            assertEquals(COMPLETED, chat.resume("ref2").result().status());
            assertEquals(3, calls.get());
            assertEquals(2, pending.size());
        }
    }

    @Test void competingHandlesCannotConsumeOrAdvanceTheSameContinuation() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var app = writer().model(ModelClient.of((request, output) -> {
            if (pending.isEmpty()) return use(EDIT_A);
            started.countDown();
            assertTrue(release.await(4, TimeUnit.SECONDS));
            return AssistantMessage.text("done");
        })).build();
        try (var a = app.conversation(store); var b = app.conversation(store)) {
            a.prompt("write").result();
            a.recordToolResults("ref1", List.of(SAVED));
            var first = CompletableFuture.supplyAsync(() -> a.resume("ref1").result());
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> b.resume("ref1").result());
                assertThrows(IllegalStateException.class, () -> b.prompt("other").result());
            } finally {
                release.countDown();
            }
            assertEquals(COMPLETED, first.get().status());
            assertThrows(IllegalStateException.class, () -> b.resume("ref1").result());
            assertEquals(4, b.messages().size());
        }
    }

    @Test void failedGenerationCanRetryWithoutRepeatingTheBatch() {
        var calls = new AtomicInteger();
        var app = writer().model(ModelClient.of((request, output) -> switch (calls.incrementAndGet()) {
            case 1 -> use(EDIT_A);
            case 2 -> throw new java.io.IOException("network");
            case 3 -> new AssistantMessage(List.of(), StopReason.ERROR);
            case 4 -> {
                assertEquals(3, dialogue(request).size());
                yield AssistantMessage.text("saved");
            }
            default -> {
                assertEquals(5, dialogue(request).size());
                yield AssistantMessage.text("next");
            }
        })).build();
        try (var chat = app.conversation(store)) {
            chat.prompt("edit").result();
            chat.recordToolResults("ref1", List.of(SAVED));
            assertEquals(MODEL_FAILED, chat.resume("ref1").result().status());
            assertEquals(MODEL_FAILED, chat.resume("ref1").result().status());
            assertEquals(COMPLETED, chat.resume("ref1").result().status());
            assertEquals(COMPLETED, chat.prompt("again").result().status());
            assertEquals(1, pending.size());
            assertEquals(7, chat.messages().size());
        }
    }

    @Test void hostResumesWithObservationsAndCannotRepeatAnExecutionId() {
        var app = writer().decisions(request -> {
            if (request.turn() > 1) {
                assertEquals(2, request.turn());
                assertEquals(1, request.observations().size());
                var result = request.observations().get(0);
                assertEquals(Observation.Status.SUCCESS, result.status());
                assertEquals("version 2", result.text());
            }
            return new Decision.Use(new Tool.Call("host", "edit", Map.of("text", "a")));
        }).build();
        try (var chat = app.conversation(store)) {
            assertEquals(NEEDS_INPUT, chat.prompt("fix").result().status());
            chat.recordToolResults("ref1", List.of(SAVED));
        }
        try (var chat = app.conversation(store)) {
            assertEquals(DUPLICATE_CALL, chat.resume("ref1").result().status());
            assertTrue(chat.messages().isEmpty());
            assertEquals(1, pending.size());
        }
    }

    @Test void exhaustedTurnBudgetCannotBeResetByAResume() {
        var app = writer().maxTurns(1).model(ModelClient.of(r -> use(EDIT_A))).build();
        try (var chat = app.conversation(store)) {
            chat.prompt("fix").result();
            chat.recordToolResults("ref1", List.of(SAVED));
            assertEquals(TURN_LIMIT, chat.resume("ref1").result().status());
            assertEquals(1, pending.size());
        }
    }

    @Test void aFailureAfterAnotherToolRetriesFromTheNewestSettledDecision() {
        var calls = new AtomicInteger();
        var app = writer().maxToolCalls(2).model(ModelClient.of((request, output) -> switch (calls.incrementAndGet()) {
            case 1 -> use(EDIT_A);
            case 2 -> use(READ_A);
            case 3 -> throw new java.io.IOException("lost response");
            default -> {
                assertTrue(request.tools().isEmpty());
                assertEquals(List.of(UserMessage.text("fix"), use(EDIT_A), ToolResultMessage.success(EDIT_A, "version 2"),
                        use(READ_A), ToolResultMessage.success(READ_A, "draft 1")), dialogue(request));
                yield AssistantMessage.text("checked");
            }
        })).build();
        try (var chat = app.conversation(store)) {
            chat.prompt("fix").result();
            chat.recordToolResults("ref1", List.of(SAVED));
            assertEquals(MODEL_FAILED, chat.resume("ref1").result().status());
        }
        try (var chat = app.conversation(store)) {
            assertEquals("checked", chat.resume("ref1").result().message());
            assertEquals(1, reads.get());
            assertEquals(1, pending.size());
            assertEquals(6, chat.messages().size());
        }
    }

    @Test void aStageResumesWithItsPublishedInputsWithoutRerunningPreviousRoles() {
        var author = new Role("author", "Draft", Set.of(), Set.of("draft"), Set.of("draft"));
        var editor = new Role("editor", "Review", Set.of("edit"), Set.of("draft"), Set.of());
        var roles = new ArrayList<String>();
        var app = writer().runtime(HarnessRuntime.sequence(author, editor, new Role("final", "Finish", Set.of())))
                .workspace(c -> {
                    c.communication(channel);
                    c.data(ContextAssembler.artifact("draft", 1, false));
                }).decisions(r -> {
                    roles.add(r.context().roleId());
                    return switch (r.context().roleId()) {
                        case "author" -> new Decision.Finish("private", Map.of("draft", "public"));
                        case "editor" -> {
                            assertEquals(1, r.context().version());
                            assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("public")));
                            if (r.turn() == 1) yield new Decision.Use(new Tool.Call("write", "edit", Map.of("text", "a")));
                            assertEquals("version 2", r.observations().get(0).text());
                            yield new Decision.Finish("reviewed");
                        }
                        default -> {
                            assertTrue(r.observations().isEmpty());
                            yield new Decision.Finish("ok");
                        }
                    };
                }).build();
        try (var chat = app.conversation(store)) {
            assertEquals(NEEDS_INPUT, chat.prompt("review").result().status());
            chat.recordToolResults("ref1", List.of(SAVED));
        }
        try (var chat = app.conversation(store)) {
            assertEquals("ok", chat.resume("ref1").result().message());
            assertEquals(List.of("author", "editor", "editor", "final"), roles);
        }
    }

    @Test void activatedSkillsSurviveReopeningButDoNotCarryOverToTheNextPrompt() {
        var workspace = Workspace.builder().communication(ctx -> channel)
                .skill(new Skill("polish", "Polish", "Polish selected text", Set.of("edit")))
                .install(Workspace.skillLoader()).build();
        var app = writer().workspace(workspace).agent(new AgentDefinition("writer", "Write")).decisions(r -> {
            boolean active = r.messages().stream().anyMatch(b -> b.text().equals("Polish selected text"));
            assertEquals(r.turn() > 1, active);
            if (!pending.isEmpty()) return new Decision.Finish("done");
            if (r.turn() == 1) return new Decision.Use(new Tool.Call("load", "load_skill", Map.of("name", "polish")));
            return new Decision.Use(new Tool.Call("write", "edit", Map.of("text", "a")));
        }).build();
        try (var chat = app.conversation(store)) {
            assertEquals(NEEDS_INPUT, chat.prompt("edit").result().status());
            chat.recordToolResults("ref1", List.of(SAVED));
        }
        try (var chat = app.conversation(store)) {
            assertEquals(COMPLETED, chat.resume("ref1").result().status());
            assertEquals(COMPLETED, chat.prompt("next").result().status());
        }
    }

    @Test void aFailedPersistenceBoundaryCannotStartAToolOrLoseTheApprovedCommand() {
        var fault = new AtomicReference<>("proposal");
        ConversationStore storage = new ConversationStore() {
            @Override public Snapshot load() { return store.load(); }
            @Override public Writer acquire() {
                var delegate = store.acquire();
                return new Writer() {
                    @Override public void commit(long version, Change change) {
                        if (change.messages().stream().anyMatch(AssistantMessage.class::isInstance)
                                && fault.compareAndSet("proposal", "receipt")) throw new IllegalStateException("offline");
                        if (change.receipt().isPresent() && fault.compareAndSet("receipt", "ok")) {
                            throw new IllegalStateException("offline");
                        }
                        delegate.commit(version, change);
                    }
                    @Override public void close() { delegate.close(); }
                };
            }
        };
        var app = writer().model(ModelClient.of(r -> pending.isEmpty() ? use(EDIT_A) : AssistantMessage.text("done"))).build();
        try (var chat = app.conversation(storage)) {
            assertEquals(RUNTIME_FAILED, chat.prompt("first").result().status());
            assertTrue(pending.isEmpty());
            assertEquals(NEEDS_INPUT, chat.prompt("second").result().status());
            assertThrows(IllegalStateException.class, () -> chat.recordToolResults("ref1", List.of(SAVED)));
            assertThrows(IllegalStateException.class, () -> chat.resume("ref1").result());
            assertEquals(3, chat.messages().size());
        }
        try (var chat = app.conversation(storage)) {
            chat.recordToolResults("ref1", List.of(SAVED));
            assertEquals("done", chat.resume("ref1").result().message());
            assertEquals(1, pending.size());
        }
    }
}
