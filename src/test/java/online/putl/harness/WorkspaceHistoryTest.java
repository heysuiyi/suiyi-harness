package online.putl.harness;

import online.putl.harness.model.*;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.resource.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceHistoryTest {
    @TempDir Path dir;
    private final ResourceRef a = article("A");
    private final ResourceRef b = article("B");
    private final Set<ResourceRef> revoked = new HashSet<>();
    private final List<ModelRequest> requests = new ArrayList<>();

    private static ResourceRef article(String name) {
        return new ResourceRef("book", new ResourceId("articles", name), Optional.of("v1"), Optional.empty());
    }

    private final Discoverable articles = new Discoverable() {
        private Resource item(ResourceRef ref) {
            return new Resource(ref, new ResourceDescriptor("chapter", "Article-" + ref.id().key(), ""));
        }
        @Override public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
            return revoked.contains(ref) ? Optional.empty() : Optional.of(item(ref));
        }
        @Override public ResourcePage discover(ResourceAccess access, ResourceQuery query) {
            return new ResourcePage(List.of(item(b)), Optional.empty());
        }
    };

    private Workspace workspace() {
        return Workspace.builder().provider("articles", ignored -> articles)
                .resource("tools", c -> {
                    var tools = c.resourceTools();
                    c.tool(tools.discoveryTool("find", "articles"));
                    c.tool(tools.on("articles", ResourceFixture.INSPECT, call -> true,
                            call -> call.observed(call.ref(), "private body " + call.ref().id().key())));
                }).build();
    }

    private static String text(ModelRequest request) {
        var result = new StringBuilder();
        for (var message : request.messages()) {
            if (message instanceof AssistantMessage answer) result.append(answer.text());
            if (message instanceof UserMessage user) user.content().forEach(x -> result.append(((TextBlock) x).text()));
            if (message instanceof ToolResultMessage tool) tool.content().forEach(x -> result.append(((TextBlock) x).text()));
        }
        return result.toString();
    }

    private static AssistantMessage call(String name, Map<String, ?> args) {
        return new AssistantMessage(List.of(new ToolCallBlock("id", name, JsonObject.of(args))), StopReason.TOOL_USE);
    }

    private static String token(ModelRequest request, String pattern) {
        var matcher = Pattern.compile(pattern).matcher(text(request));
        assertTrue(matcher.find(), () -> text(request));
        return matcher.group(1);
    }

    private Harness app(String proposal, boolean supportsMixed) {
        return appBuilder(proposal, supportsMixed).build();
    }

    private HarnessBuilder appBuilder(String proposal, boolean supportsMixed) {
        var model = new ModelAdapter() {
            @Override public ModelCapabilities capabilities() {
                return new ModelCapabilities(true, true, false, supportsMixed);
            }
            @Override public AssistantMessage generate(ModelRequest request, ModelOutput output) {
                requests.add(request);
                boolean enabled = request.tools().stream().anyMatch(t -> t.name().equals("harness_finish"));
                if (requests.size() < 4) assertFalse(enabled);
                return switch (requests.size()) {
                    case 1 -> AssistantMessage.text("Only about A");
                    case 2 -> call("find", Map.of("text", "other", "cursor", ""));
                    case 3 -> call("inspect", Map.of("ref", token(request, "ref=(r[a-z0-9]+) type=chapter name=Article-B")));
                    case 4 -> {
                        assertEquals(supportsMixed && !proposal.equals("narrow"), enabled);
                        if (!enabled) yield AssistantMessage.text("Mixed material");
                        String source = token(request, "source=(e[a-z0-9]+)");
                        var ids = switch (proposal) {
                            case "switch" -> List.of(source);
                            case "invalid" -> List.of(source, "unknown");
                            default -> List.of();
                        };
                        var finish = call("harness_finish", Map.of("subjects", ids)).toolCalls().get(0);
                        output.text("Mixed material");
                        yield new AssistantMessage(List.of(TextBlock.of("Mixed material"), finish), StopReason.TOOL_USE);
                    }
                    default -> AssistantMessage.text("done");
                };
            }
        };
        return Harness.builder().workspace(workspace()).model(ModelClient.of(model));
    }

    private void firstTwo(Conversation chat) {
        assertEquals(COMPLETED, chat.prompt(new TaskRequest("Read", List.of(a), WorkspaceFocus.EMPTY)).result().status());
        var result = chat.prompt("Find a similar article").result();
        assertEquals(COMPLETED, result.status(), result::message);
        assertEquals("Mixed material", result.message());
    }

    @Test void optionalDeclarationCanBeDroppedAndTheExactInputIsCheckedAgainWithoutAnotherTurn() {
        var checked = new ArrayList<ModelRequest>();
        var app = appBuilder("narrow", true).requestBudget(50, 10, turn -> {
            var input = turn.modelInput().orElseThrow();
            checked.add(input);
            return input.tools().stream().anyMatch(t -> t.name().equals("harness_finish")) ? 41 : 40;
        }).build();
        try (var handle = app.openWorkspace("book", "reader"); var chat = handle.conversation()) {
            firstTwo(chat);
            assertEquals(4, requests.size());
            assertEquals(5, checked.size());
            var full = checked.get(3);
            var reduced = checked.get(4);
            assertEquals(full.messages(), reduced.messages());
            assertEquals(full.tools().subList(0, full.tools().size() - 1), reduced.tools());
            assertSame(reduced, requests.get(3));
        }
    }

    @Test void confirmedSubjectSurvivesReopenButCannotAuthorizeTheOtherSource() {
        var path = dir.resolve("book.jsonl");
        try (var handle = app("switch", true).openWorkspace("book", "reader")) {
            try (var chat = handle.conversation(ConversationStore.jsonl(path))) {
                firstTwo(chat);
                assertTrue(chat.messages().get(chat.messages().size() - 1) instanceof ToolResultMessage);
            }
            revoked.add(a);
            try (var chat = handle.conversation(ConversationStore.jsonl(path))) {
                assertEquals(COMPLETED, chat.prompt("Shorten it").result().status());
                String sent = text(requests.get(4));
                assertTrue(sent.contains("Article-B"), sent);
                assertFalse(sent.contains("Only about A"));
                assertFalse(sent.contains("Mixed material"));
                assertFalse(sent.contains("source="));
                assertEquals(COMPLETED, chat.prompt(TaskRequest.independent("Change topic")).result().status());
                assertEquals("Change topic", text(requests.get(5)));
            }
        }
    }

    @Test void automaticAndInvalidOrEmptySuggestionsKeepAWithoutReplayingB() {
        for (String proposal : List.of("auto", "invalid", "keep")) {
            requests.clear();
            revoked.clear();
            try (var handle = app(proposal, !proposal.equals("auto")).openWorkspace("book", "reader");
                 var chat = handle.conversation()) {
                firstTwo(chat);
                revoked.add(b);
                assertEquals(COMPLETED, chat.prompt("Continue").result().status());
                String sent = text(requests.get(4));
                assertTrue(sent.contains("Only about A"), sent);
                assertTrue(sent.contains("Article-A"));
                assertFalse(sent.contains("Mixed material"));
                assertFalse(sent.contains("Article-B"));
                chat.compact("summary of B", 0);
                assertEquals(COMPLETED, chat.prompt("Continue").result().status());
                assertFalse(text(requests.get(5)).contains("summary of B"));
            }
        }
    }

    @Test void workspaceHistoryCannotBeReopenedThroughAnUnboundClientOrForeignWorkspace() {
        var store = ConversationStore.memory();
        var app = app("switch", true);
        try (var space = app.openWorkspace("book", "reader"); var chat = space.conversation(store)) {
            firstTwo(chat);
            chat.compact("secret", 0);
        }
        var ordinary = Harness.builder().model(ModelClient.of(input -> fail("Must not send"))).build();
        try (var unbound = ordinary.conversation(store);
             var foreign = app.openWorkspace("another", "reader");
             var chat = foreign.conversation(store)) {
            assertThrows(SecurityException.class, () -> unbound.prompt("leak").result());
            assertThrows(SecurityException.class, () -> chat.prompt("leak").result());
            assertThrows(SecurityException.class, chat::entries);
        }
    }

    @Test void acceptedMixedAnswerCanHaveAFollowUpWithoutReplayingTheControlCall() {
        try (var handle = app("switch", true).openWorkspace("book", "reader"); var chat = handle.conversation()) {
            chat.prompt(new TaskRequest("Read", List.of(a), WorkspaceFocus.EMPTY)).result();
            assertEquals("done", chat.prompt("Find").followUp("Verify").result().message());
            var followUp = requests.get(4);
            assertTrue(text(followUp).contains("Mixed material"));
            assertTrue(text(followUp).endsWith("Verify"));
            assertFalse(followUp.messages().stream().anyMatch(m -> m instanceof ToolResultMessage r
                    && r.toolName().equals("harness_finish")));
        }
    }

    @Test void revokedPinnedSubjectFailsClosedButIndependentPromptStillWorks() {
        var sent = new AtomicInteger();
        var app = Harness.builder().workspace(workspace()).model(ModelClient.of(request -> {
            sent.incrementAndGet();
            return AssistantMessage.text("answer");
        })).build();
        try (var handle = app.openWorkspace("book", "reader"); var chat = handle.conversation()) {
            var request = new TaskRequest("Read", List.of(a), WorkspaceFocus.EMPTY);
            assertEquals(COMPLETED, chat.prompt(request).result().status());
            revoked.add(a);
            assertEquals(DENIED, chat.prompt("Same").result().status());
            assertEquals(1, sent.get());
            assertEquals(COMPLETED, chat.prompt(TaskRequest.independent("New")).result().status());
        }
    }
}
