package online.putl.harness.model.message;

import online.putl.harness.model.content.*;
import org.junit.jupiter.api.Test;

import java.util.*;

import static online.putl.harness.model.message.StopReason.*;
import static org.junit.jupiter.api.Assertions.*;

class MessageTest {
    private static final ToolCallBlock FIRST = new ToolCallBlock("id-1", "read", JsonObject.empty());
    private static final ToolCallBlock SECOND = new ToolCallBlock("id-2", "read", JsonObject.of(Map.of("page", 2)));

    @Test void mixedContentKeepsItsOrderWithoutExposingSummariesInTheAnswer() {
        var parts = List.of(TextBlock.of("First "), new ReasoningSummaryBlock("private"), FIRST,
                TextBlock.of("second."), SECOND);
        var source = new ArrayList<AssistantBlock>(parts);
        var response = new AssistantMessage(source, TOOL_USE);
        source.clear();
        assertEquals(parts, response.content());
        assertEquals("First second.", response.text());
        assertTrue(response.hasToolCalls());
        assertEquals(List.of(FIRST, SECOND), response.toolCalls());
        assertThrows(UnsupportedOperationException.class, response.content()::clear);
        assertThrows(UnsupportedOperationException.class, response.toolCalls()::clear);
        assertEquals("", AssistantMessage.text("").text());
        assertFalse(AssistantMessage.text("done").hasToolCalls());
    }

    @Test void aCompleteResponseMustAgreeWithItsToolCalls() {
        assertThrows(IllegalArgumentException.class, () -> new AssistantMessage(List.of(FIRST), STOP));
        assertThrows(IllegalArgumentException.class, () -> new AssistantMessage(List.of(TextBlock.of("ok")), TOOL_USE));
        var duplicate = new ToolCallBlock(FIRST.id(), "other", JsonObject.empty());
        assertThrows(IllegalArgumentException.class, () -> new AssistantMessage(List.of(FIRST, duplicate), TOOL_USE));
        assertEquals(TOOL_USE, new AssistantMessage(List.of(FIRST), TOOL_USE).stopReason());
    }

    @Test void incompleteResponsesCanRetainFragmentsForInspection() {
        var partial = ToolCallBlock.invalid("id", "read", "partial object");
        for (var reason : List.of(LENGTH, ABORTED, ERROR)) {
            var response = new AssistantMessage(List.of(TextBlock.of("half"), partial), reason);
            assertEquals(reason, response.stopReason());
            assertEquals(List.of(partial), response.toolCalls());
            assertTrue(new AssistantMessage(List.of(), reason).content().isEmpty());
        }
    }

    @Test void userAndToolContentAreImmutableAndResultsReferToTheOriginalCall() {
        var parts = new ArrayList<DataBlock>();
        parts.add(TextBlock.of("private"));
        parts.add(ImageBlock.from(new byte[] { 1 }, "image/png"));
        var user = new UserMessage(parts);
        var result = new ToolResultMessage(SECOND.id(), SECOND.name(), parts, false);
        parts.clear();
        assertEquals(2, user.content().size());
        assertEquals(user.content(), result.content());
        var success = ToolResultMessage.success(SECOND, "page");
        assertEquals(SECOND.id(), success.toolCallId());
        assertEquals(SECOND.name(), success.toolName());
        assertFalse(success.isError());
        assertTrue(ToolResultMessage.error(FIRST, "missing").isError());
        assertThrows(IllegalArgumentException.class, () -> new UserMessage(List.of()));
        assertThrows(IllegalArgumentException.class, () -> new ToolResultMessage("", "read", List.of(), false));
    }

    @Test void unknownUsageIsDistinctFromZero() {
        assertTrue(AssistantMessage.text("done").usage().inputTokens().isEmpty());
        assertEquals(OptionalLong.of(0), Usage.of(0, 12).inputTokens());
        assertTrue(Usage.of(0, 12).reasoningTokens().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Usage.of(-1, 0));
    }

    @Test void signaturesRequireAnOriginAndAMatchingBlock() {
        var signatures = new HashMap<>(Map.of(1, "private signature"));
        var info = new ResponseInfo(Optional.of("provider"), Optional.of("api"), Optional.of("model"),
                Optional.of("private response id"), Optional.empty(), signatures);
        signatures.clear();
        assertTrue(info.matches("provider", "api", "model"));
        assertFalse(info.matches("provider", "other", "model"));
        assertEquals("private signature", info.signatures().get(1));
        var summary = new ReasoningSummaryBlock("private summary");
        var message = new AssistantMessage(List.of(summary, FIRST), TOOL_USE, Usage.of(1, 2), info);
        assertThrows(IllegalArgumentException.class, () -> new AssistantMessage(List.of(FIRST), TOOL_USE, Usage.unknown(), info));
        assertThrows(IllegalArgumentException.class, () -> new ResponseInfo(Optional.of("provider"), Optional.empty(),
                Optional.of("model"), Optional.empty(), Optional.empty(), info.signatures()));
        for (var item : List.of(info.withError("private error"), summary, message, TextBlock.of("private text"),
                new SystemMessage("private"), UserMessage.text("private"), ToolResultMessage.error(FIRST, "private"))) {
            assertFalse(item.toString().contains("private"));
        }
    }
}
