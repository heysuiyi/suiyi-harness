package online.putl.harness.model;

import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import org.junit.jupiter.api.Test;

import java.util.*;

import static online.putl.harness.model.message.StopReason.*;
import static org.junit.jupiter.api.Assertions.*;

class ModelRequestTest {
    private static final ToolDefinition READ = ToolDefinition.of("read", "Read a draft", Map.of("type", "object"));
    private static final ToolCallBlock A = new ToolCallBlock("a", "read", JsonObject.of(Map.of("draft", 1)));
    private static final ToolCallBlock B = new ToolCallBlock("b", "read", JsonObject.of(Map.of("draft", 2)));
    private static final AssistantMessage BOTH = new AssistantMessage(List.of(A, B), TOOL_USE);
    private static final ToolResultMessage FIRST = ToolResultMessage.success(A, "draft one");
    private static final ToolResultMessage SECOND = ToolResultMessage.error(B, "inaccessible");

    @Test void builderSnapshotsMultimodalInputAndExplicitGenerationSettings() {
        var image = ImageBlock.from(new byte[]{1}, "image/png");
        var model = new ModelRef("local", "editor");
        var options = GenerationOptions.builder().temperature(0).maxOutputTokens(200).topP(0.8)
                .stopSequences("private").reasoningEffort("low")
                .toolChoice(GenerationOptions.ToolChoice.REQUIRED)
                .responseFormat(GenerationOptions.ResponseFormat.JSON_OBJECT).build();
        var builder = ModelRequest.builder().model(model).options(options).system("private")
                .user("draft").assistant("Which one?").user(TextBlock.of("this"), image).tool(READ);
        var request = builder.build();
        builder.user("next").tool(ToolDefinition.of("other", "Other tool", Map.of()));
        assertEquals(List.of(new SystemMessage("private"), UserMessage.text("draft"),
                AssistantMessage.text("Which one?"), new UserMessage(List.of(TextBlock.of("this"), image))),
                request.messages());
        assertEquals(Optional.of(model), request.model());
        assertEquals(options, request.options());
        assertEquals(List.of(READ), request.tools());
        assertThrows(UnsupportedOperationException.class, request.messages()::clear);
        assertThrows(UnsupportedOperationException.class, request.tools()::clear);
        assertThrows(UnsupportedOperationException.class, options.stopSequences()::clear);
        assertFalse(request.toString().contains("private"));
        assertFalse(options.toString().contains("private"));
        assertTrue(ModelRequest.text("draft").options().temperature().isEmpty());
    }

    @Test void invalidSettingsAreCaughtBeforeGeneration() {
        assertThrows(IllegalArgumentException.class, () -> new ModelRef(" ", "editor"));
        assertThrows(IllegalArgumentException.class, () -> GenerationOptions.builder().temperature(Double.NaN).build());
        assertThrows(IllegalArgumentException.class, () -> GenerationOptions.builder().topP(1.01).build());
        assertThrows(IllegalArgumentException.class, () -> GenerationOptions.builder().topP(Double.NaN).build());
        assertThrows(IllegalArgumentException.class, () -> GenerationOptions.builder().maxOutputTokens(0).build());
        assertThrows(IllegalArgumentException.class, () -> GenerationOptions.builder().stopSequences("").build());
        assertThrows(IllegalArgumentException.class, () -> GenerationOptions.builder().reasoningEffort(" ").build());
        assertThrows(IllegalArgumentException.class, () -> ModelRequest.builder().build());
        var required = GenerationOptions.builder().toolChoice(GenerationOptions.ToolChoice.REQUIRED).build();
        assertThrows(IllegalArgumentException.class, () -> ModelRequest.builder().user("go").options(required).build());
        assertThrows(IllegalArgumentException.class, () -> ModelRequest.builder().user("go").tool(READ).tool(READ).build());
    }

    @Test void parallelResultsPreserveOrderAndDoNotGrantAccessToHistoricalTools() {
        var history = List.of(UserMessage.text("compare"), BOTH, SECOND, FIRST, AssistantMessage.text("one missing"),
                UserMessage.text("try again"), new AssistantMessage(List.of(B), TOOL_USE), SECOND);
        var request = ModelRequest.builder().messages(history).build();
        assertEquals(history, request.messages());
        assertTrue(request.tools().isEmpty());
    }

    @Test void onlyAnExactResolvedRouteCanReusePrivateReplayData() {
        var info = new ResponseInfo(Optional.of("provider"), Optional.of("api"), Optional.of("model"),
                Optional.of("response-id"), Optional.empty(), Map.of(0, "private signature"));
        var assistant = new AssistantMessage(BOTH.content(), TOOL_USE, Usage.of(22, 8), info);
        var request = ModelRequest.builder().user("compare").message(assistant).message(SECOND).message(FIRST).build();
        assertSame(assistant, request.messagesFor("provider", "api", "model").get(1));
        for (var other : List.of(request.messagesFor("other", "api", "model"),
                request.messagesFor("provider", "other", "model"), request.messagesFor("provider", "api", "other"))) {
            var projected = (AssistantMessage) other.get(1);
            assertEquals(assistant.toolCalls(), projected.toolCalls());
            assertEquals(assistant.usage(), projected.usage());
            assertTrue(projected.response().signatures().isEmpty());
            assertTrue(projected.response().responseId().isEmpty());
            assertEquals(List.of(SECOND, FIRST), other.subList(2, 4));
            assertThrows(UnsupportedOperationException.class, other::clear);
        }
        assertSame(assistant, request.messages().get(1));
        assertEquals("private signature", assistant.response().signatures().get(0));
    }

    @Test void historyMustContainContiguousResultsForEveryRequestedTool() {
        rejects(FIRST);
        rejects(BOTH);
        rejects(BOTH, SECOND);
        rejects(BOTH, FIRST, FIRST);
        rejects(BOTH, FIRST, UserMessage.text("continue"), SECOND);
        rejects(BOTH, FIRST, new ToolResultMessage("b", "edit", List.of(), false));
        rejects(BOTH, FIRST, SECOND, FIRST);
    }

    @Test void failedResponsesAndIncompleteToolCallsRemainInspectableOutsideModelInput() {
        for (var reason : List.of(ERROR, ABORTED)) rejects(new AssistantMessage(List.of(), reason));
        rejects(new AssistantMessage(List.of(A), LENGTH), FIRST);
        var invalid = ToolCallBlock.invalid("a", "read", "invalid JSON");
        rejects(new AssistantMessage(List.of(invalid), TOOL_USE), ToolResultMessage.error(invalid, "bad request"));
        var truncatedText = new AssistantMessage(List.of(TextBlock.of("partial")), LENGTH);
        assertDoesNotThrow(() -> ModelRequest.builder().message(truncatedText).user("continue").build());
    }

    private static void rejects(Message... messages) {
        assertThrows(IllegalArgumentException.class, () ->
                ModelRequest.builder().user("go").messages(List.of(messages)).build());
    }
}
