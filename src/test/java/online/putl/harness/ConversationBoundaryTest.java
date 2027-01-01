package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.ModelRequest;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ConversationBoundaryTest {
    @TempDir Path directory;
    private final List<ModelRequest> requests = new ArrayList<>();

    private ConversationStore reopen() { return ConversationStore.jsonl(directory.resolve("book.jsonl")); }

    private ModelClient model() {
        return ModelClient.of(request -> {
            requests.add(request);
            return AssistantMessage.text("answer-" + requests.size());
        });
    }

    private List<String> dialogue() {
        var texts = new ArrayList<String>();
        for (var message : requests.get(requests.size() - 1).messages()) {
            if (message instanceof UserMessage user) {
                for (var block : user.content()) if (block instanceof TextBlock text) texts.add(text.text());
            }
            if (message instanceof AssistantMessage assistant) texts.add(assistant.text());
        }
        return texts;
    }

    @Test void independentBoundaryFollowsTheBranchAndExcludesEarlierSummariesAfterReopen() {
        var app = Harness.builder().model(model()).build();
        var store = reopen();
        String old;
        String fresh;
        try (var chat = app.conversation(store)) {
            assertEquals(COMPLETED, chat.prompt("old").result().status());
            chat.compact("old summary", 0);
            old = store.load().leafId().orElseThrow();
            assertEquals(COMPLETED, chat.prompt(TaskRequest.independent("fresh")).result().status());
            fresh = store.load().leafId().orElseThrow();
            assertEquals(List.of("fresh"), dialogue());
            assertEquals(4, chat.messages().size());
        }
        try (var chat = app.conversation(reopen())) {
            assertEquals(COMPLETED, chat.prompt("next").result().status());
            assertEquals(List.of("fresh", "answer-2", "next"), dialogue());
            chat.branch(old);
            assertEquals(COMPLETED, chat.prompt("back").result().status());
            assertEquals(List.of("old summary", "back"), dialogue());
            chat.branch(fresh);
            chat.compact("new summary", 0);
            assertEquals(COMPLETED, chat.prompt("later").result().status());
            assertEquals(List.of("new summary", "later"), dialogue());
        }
    }

    @Test void scopedFollowUpsKeepTheirActualAnswersAcrossBranchAndMidSegmentCompaction() {
        var workspace = Workspace.builder().provider("article", ignored -> (access, ref) -> Optional.empty()).build();
        var app = Harness.builder().workspace(workspace).model(model()).build();
        var store = reopen();
        String leaf;
        try (var handle = app.openWorkspace("book", "reader"); var chat = handle.conversation(store)) {
            assertEquals(COMPLETED, chat.prompt("old").result().status());
            assertEquals(COMPLETED, chat.prompt(TaskRequest.independent("outline")).followUp("shorten").result().status());
            leaf = store.load().leafId().orElseThrow();
        }
        try (var handle = app.openWorkspace("book", "reader"); var chat = handle.conversation(reopen())) {
            assertEquals(COMPLETED, chat.prompt("next").result().status());
            assertEquals(List.of("outline", "answer-2", "shorten", "answer-3", "next"), dialogue());
            chat.branch(leaf);
            chat.compact("outline summary", 1);
        }
        try (var handle = app.openWorkspace("book", "reader"); var chat = handle.conversation(reopen())) {
            assertEquals(COMPLETED, chat.prompt("later").result().status());
            assertEquals(List.of("shorten", "answer-3", "outline summary", "later"), dialogue());
            chat.branch(leaf);
            chat.compact("unused", 20);
            assertEquals(2, reopen().load().projection().offset());
            assertEquals(COMPLETED, chat.prompt("retry").result().status());
            assertEquals(List.of("outline", "answer-2", "shorten", "answer-3", "retry"), dialogue());
        }
    }

    @Test void approvalAfterATextOnlyTurnRestoresTheExactFollowUpAndOriginalTaskOnce() {
        var channel = new Communication() {
            @Override public Optional<String> deferTools(PendingBatch batch) { return Optional.of("ref"); }
        };
        var edit = new ToolCallBlock("provider-id", "edit", JsonObject.of(Map.of("text", "title")));
        var proposal = new AssistantMessage(List.of(edit), StopReason.TOOL_USE);
        var app = Harness.builder().workspace(c -> c.communication(channel)).standardApprovals()
                .tool(Tool.of(new Tool.Spec("edit", "Edit", Map.of("text", "Text")), i -> true,
                        i -> fail("The host owns deferred writes")), ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.HIGH))
                .model(ModelClient.of(request -> {
                    requests.add(request);
                    return switch (requests.size()) {
                        case 1 -> AssistantMessage.text("old answer");
                        case 2 -> AssistantMessage.text("outline answer");
                        case 3 -> proposal;
                        case 4 -> AssistantMessage.text("saved");
                        default -> fail("Duplicate generation");
                    };
                })).build();
        try (var chat = app.conversation(reopen())) {
            assertEquals(COMPLETED, chat.prompt("prior").result().status());
            assertEquals(NEEDS_INPUT, chat.prompt(TaskRequest.independent("outline"))
                    .followUp("edit the title only").result().status());
        }
        assertEquals(2, reopen().load().continuation().orElseThrow().messageStart());
        try (var chat = app.conversation(reopen())) {
            chat.recordToolResults("ref", List.of(ToolOutcome.success(0, "version 2")));
        }
        try (var chat = app.conversation(reopen())) {
            assertEquals(COMPLETED, chat.resume("ref").result().status());
            var resumed = requests.get(3).messages().stream().filter(m -> !(m instanceof SystemMessage)).toList();
            assertEquals(List.of(UserMessage.text("outline"), AssistantMessage.text("outline answer"),
                    UserMessage.text("edit the title only"), proposal, ToolResultMessage.success(edit, "version 2")), resumed);
        }
    }
}
