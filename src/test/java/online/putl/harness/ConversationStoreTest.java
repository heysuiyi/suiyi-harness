package online.putl.harness;

import online.putl.harness.ConversationEntry.*;
import online.putl.harness.ConversationStore.*;
import online.putl.harness.approval.*;
import online.putl.harness.core.PausedTurn;
import online.putl.harness.core.RunResult;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ConversationStoreTest {
    @TempDir Path directory;

    private Path path() { return directory.resolve("sessions").resolve("draft.jsonl"); }
    private ConversationStore reopen() { return ConversationStore.jsonl(path()); }

    private static void commit(ConversationStore store, Change change) {
        try (var writer = store.acquire()) { writer.commit(store.load().version(), change); }
    }

    private static JsonObject arguments() {
        return JsonObject.of(Map.of("kind", "message", "@class", "no.such.Type",
                "nested", Arrays.asList(null, false, 5, 5L, 1.25F, 1.25D, (short) 2, (byte) 1,
                        Map.of("a/b~", new BigDecimal("1.000"), "a", Map.of("b~", BigInteger.ONE)))));
    }

    @Test void jsonlPreservesRichMessagesAndMetadataWithoutExecutingOrConvertingData() throws IOException {
        var image = ImageBlock.from(new byte[] {1, 2, 3}, "image/png");
        var call = new ToolCallBlock("c", "edit", arguments());
        var info = new ResponseInfo(Optional.of("gateway"), Optional.of("api"), Optional.of("model"),
                Optional.of("response"), Optional.empty(), Map.of(1, "opaque"));
        var reply = new AssistantMessage(List.of(TextBlock.of("答复"), new ReasoningSummaryBlock("summary"), call),
                StopReason.TOOL_USE, Usage.of(0, 12), info);
        List<Message> messages = List.of(new SystemMessage("safe"), new UserMessage(List.of(
                        TextBlock.of("🖊️\n".repeat(9_000)), image)), reply,
                new ToolResultMessage(call.id(), call.name(), List.of(image, TextBlock.of("failed")), true),
                new AssistantMessage(List.of(ToolCallBlock.invalid("bad", "edit", "truncated")),
                        StopReason.ERROR, Usage.unknown(), ResponseInfo.unknown().withError("error")));
        var extra = new Custom("annotation", arguments());
        var store = reopen();
        Snapshot submitted;
        try (var writer = store.acquire()) {
            writer.commit(0, new Change(messages, Optional.empty(), Optional.empty(), List.of(extra)));
            submitted = store.load();
        }
        var restored = reopen().load();
        assertEquals(submitted, restored);
        assertEquals(messages, restored.messages());
        assertEquals(extra, restored.entries().get(messages.size()).content());
        assertEquals(1, Files.readAllLines(path()).size());
        assertFalse(restored.toString().contains("annotation"));
        assertThrows(UnsupportedOperationException.class, () -> restored.entries().clear());
    }

    @Test void pendingTurnPreservesResourcesEvidenceAndNestedCallArgumentsAcrossRestart() {
        var article = new ResourceRef("workspace", new ResourceId("article", "42"),
                Optional.of("v1"), Optional.of(new Selector("paragraph", "2")));
        var page = new ResourceHistory.Page(List.of(new Resource(article,
                new ResourceDescriptor("draft", "title", "description"))),
                new ResourceHistory.Cursor("next", new ResourceHistory.PageKey("find", "query", "raw")), "list");
        var resources = new ResourceHistory(Map.of(article, "r1"),
                Map.of("p", page, "r", new ResourceHistory.Read(article, "body")));
        var task = new TaskRequest("edit", List.of(article), new WorkspaceFocus(Optional.of(article), List.of(), List.of()));
        var evidence = new TextEvidence("r1", "v1", "text", 0, 4, 0);
        var first = new Observation(1, 2, new Tool.Call("read", "read", Map.of()), Observation.Status.SUCCESS,
                "body", List.of(evidence));
        var call = new Tool.Call("uuid", "edit", arguments());
        var turn = new PausedTurn(2, 4, 1, 0, 2, true, List.of(first), List.of(call));
        var pending = new Continuation("ref", task, Optional.of("strict"), List.of("polish"),
                1, "writer", "change", new ArtifactStore.Snapshot(2, Map.of("draft", "private")), resources, turn);
        var request = new ToolCallBlock("model-id", "edit", arguments());
        var reply = new AssistantMessage(List.of(request), StopReason.TOOL_USE);
        commit(reopen(), new Change(List.of(UserMessage.text("edit"), reply), Optional.of(pending), Optional.empty()));
        commit(reopen(), Change.custom("ui", JsonObject.empty()));
        var snapshot = reopen().load();
        assertEquals(pending, snapshot.continuation().orElseThrow());
        assertThrows(IllegalStateException.class, () -> commit(reopen(), Change.compact("old", 0)));
        assertThrows(IllegalStateException.class, () -> commit(reopen(), Change.branch(snapshot.entries().get(0).id())));
        assertEquals(snapshot, reopen().load());
    }

    @Test void realApprovalResumesOnANewStoreAndNeverDispatchesTheWriteTwice() {
        var decisions = new AtomicInteger();
        var channel = new Communication() {
            @Override public Optional<String> deferTools(PendingBatch batch) { return Optional.of("ref"); }
        };
        var edit = new ToolCallBlock("model-id", "edit", JsonObject.of(Map.of("text", "changed")));
        var app = Harness.builder().workspace(c -> c.communication(channel)).standardApprovals()
                .tool(Tool.of(new Tool.Spec("edit", "Edit", Map.of("text", "Text")), i -> true,
                        i -> fail("The host owns deferred writes")), ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.HIGH))
                .model(ModelClient.of((request, output) -> switch (decisions.incrementAndGet()) {
                    case 1 -> new AssistantMessage(List.of(edit), StopReason.TOOL_USE);
                    case 2 -> AssistantMessage.text("saved");
                    default -> fail("Duplicate model call");
                })).build();
        try (var chat = app.conversation(reopen())) {
            assertEquals(RunResult.Status.NEEDS_INPUT, chat.prompt("please edit").result().status());
        }
        var results = List.of(ToolOutcome.success(0, "version 2"));
        try (var chat = app.conversation(reopen())) {
            chat.recordToolResults("ref", results);
        }
        try (var chat = app.conversation(reopen())) {
            chat.recordToolResults("ref", results);
            assertThrows(IllegalStateException.class,
                    () -> chat.recordToolResults("ref", List.of(ToolOutcome.denied(0, "different"))));
            assertEquals(RunResult.Status.COMPLETED, chat.resume("ref").result().status());
        }
        var restored = reopen().load();
        assertEquals(2, decisions.get());
        assertEquals(ToolResultMessage.success(edit, "version 2"), restored.messages().get(2));
        assertEquals(Set.of(3), restored.settledEnds());
        assertTrue(restored.continuation().isEmpty());
    }

    @Test void compactionKeepsWholePromptsAndReceiptAnchorsBelongOnlyToTheirBranch() {
        for (var store : List.of(ConversationStore.memory(), reopen())) {
            var first = List.<Message>of(UserMessage.text("read"), AssistantMessage.text("body"));
            var call = new ToolCallBlock("id", "edit", JsonObject.empty());
            var second = List.<Message>of(UserMessage.text("edit"),
                    new AssistantMessage(List.of(call), StopReason.TOOL_USE), ToolResultMessage.success(call, "ok"));
            commit(store, Change.append(first));
            var shared = store.load();
            var receipt = new Receipt("reference", List.of(ToolOutcome.success(0, "ok")), 5);
            commit(store, new Change(second, Optional.empty(), Optional.of(receipt), List.of(new Custom("ui", arguments()))));
            commit(store, Change.compact("read summary", 1));
            var compressed = store.load();
            assertEquals(5, compressed.messages().size());
            assertEquals(Set.of(5), compressed.settledEnds());
            assertEquals(new Projection(Optional.of("read summary"), second, 2, Set.of(3)), compressed.projection());
            commit(store, Change.compact("updated", 8));
            assertEquals(second, store.load().projection().messages());
            commit(store, Change.branch(shared.leafId().orElseThrow()));
            assertEquals(first, store.load().messages());
            assertTrue(store.load().projection().summary().isEmpty());
            commit(store, Change.append(second));
            var other = store.load();
            assertTrue(other.settledEnds().isEmpty());
            assertEquals(5, other.branch().size());
            assertEquals(shared.leafId(), other.branch().get(2).parentId());
            assertTrue(other.receipts().containsKey("reference"));
            assertThrows(IllegalStateException.class, () -> commit(store,
                    new Change(second, Optional.empty(), Optional.of(receipt))));
            assertEquals(other, store.load());
            commit(store, Change.branch(compressed.leafId().orElseThrow()));
            assertEquals(compressed.projection(), store.load().projection());
            commit(store, Change.compact("all", 0));
            commit(store, Change.append(first));
            assertEquals(new Projection(Optional.of("all"), first, 5, Set.of()), store.load().projection());
            assertEquals(first, shared.messages());
            if (store instanceof JsonlConversationStore) assertEquals(store.load(), reopen().load());
        }
    }

    @Test void onlyOneLiveWriterAcrossStoresAndStaleOrClosedWritersCannotPublish() {
        var one = reopen();
        var two = reopen();
        var append = Change.append(List.of(UserMessage.text("hello")));
        var writer = one.acquire();
        try (writer) {
            assertThrows(IllegalStateException.class, one::acquire);
            assertThrows(IllegalStateException.class, two::acquire);
            writer.commit(0, append);
            assertEquals(one.load(), two.load());
        }
        writer.close();
        try (var next = two.acquire()) {
            assertThrows(IllegalStateException.class, () -> writer.commit(1, append));
            assertThrows(ConcurrentModificationException.class, () -> next.commit(0, append));
            assertThrows(IllegalArgumentException.class, () -> next.commit(1, Change.branch("unknown")));
            next.commit(1, append);
        }
        assertEquals(2, reopen().load().version());
        assertEquals(2, one.load().version());
        commit(one, append);
        assertEquals(3, two.load().version());
    }

    @Test void onlyAnUnterminatedTailCanBeRecoveredAndCompleteCorruptionFailsClosed() throws IOException {
        var append = Change.append(List.of(UserMessage.text("sensitive")));
        var reader = reopen();
        commit(reader, append);
        String first = Files.readString(path());
        Files.writeString(path(), "{\"format\":1", StandardOpenOption.APPEND);
        assertEquals(1, reader.load().version());
        commit(reader, append);
        assertEquals(2, reopen().load().version());
        assertTrue(Files.readString(path()).startsWith(first));
        assertEquals(2, Files.readAllLines(path()).size());
        Files.writeString(path(), first, StandardOpenOption.APPEND);
        var failure = assertThrows(IllegalStateException.class, reopen()::load);
        assertFalse(failure.getMessage().contains("sensitive"));
        assertThrows(IllegalStateException.class, reopen()::acquire);
        Files.writeString(path(), first.replace("\"kind\":\"user\"", "\"kind\":\"java.lang.ProcessBuilder\""));
        assertThrows(IllegalStateException.class, reopen()::acquire);
        Files.writeString(path(), first);
        commit(reopen(), append);
        assertEquals(2, reopen().load().version());
    }

    @Test void aBusyFileLockDoesNotLeaveTheLocalLeaseStuck() throws IOException {
        var store = reopen();
        Files.createDirectories(path().getParent());
        var lock = path().resolveSibling(path().getFileName() + ".lock");
        try (var file = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var held = file.lock()) {
            assertTrue(held.isValid());
            assertThrows(IllegalStateException.class, store::acquire);
        }
        commit(store, Change.append(List.of(UserMessage.text("ok"))));
        assertEquals(1, reopen().load().version());
    }

    @Test void failedPersistenceDoesNotPublishAnEntryOrConsumeItsReceipt() {
        var log = new ConversationLog();
        var change = new Change(List.of(), Optional.empty(), Optional.of(new Receipt("host", List.of(), -1)),
                List.of(new Custom("marker", arguments())));
        var commit = log.prepare(0, change);
        assertThrows(IllegalStateException.class, () -> log.apply(commit, ignored -> {
            throw new IllegalStateException("write failed");
        }));
        assertEquals(Snapshot.empty(), log.snapshot());
        log.apply(commit);
        assertEquals(1, log.snapshot().entries().size());
        assertEquals(Set.of("host"), log.snapshot().receipts().keySet());
    }

    @Test void hostStoreCanApplyTheSameTransitionsWithoutOwningTreeRules() {
        var start = Snapshot.empty();
        var next = start.next(Change.append(List.of(UserMessage.text("author"))));
        var annotated = next.next(Change.custom("activity", arguments()));
        assertEquals(2, annotated.version());
        assertEquals(next.messages(), annotated.messages());
        assertEquals(next.leafId(), annotated.entries().get(1).parentId());
        assertTrue(start.entries().isEmpty());
    }
}
