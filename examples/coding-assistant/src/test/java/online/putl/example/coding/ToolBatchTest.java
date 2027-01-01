package online.putl.example.coding;

import online.putl.harness.core.RunResult;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.content.JsonObject;
import online.putl.harness.model.content.ToolCallBlock;
import online.putl.harness.model.message.*;
import online.putl.harness.runtime.observation.Observation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static online.putl.harness.runtime.observation.Observation.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ToolBatchTest {
    @TempDir Path root;
    private final StringWriter log = new StringWriter();

    private RunResult dispatch(BufferedReader replies, ToolCallBlock... calls) throws Exception {
        var terminal = new Terminal(replies, new PrintWriter(Writer.nullWriter()), new PrintWriter(log), true);
        var secrets = new Secrets(null);
        var project = new Project(root, secrets);
        var shell = new Shell(project, Duration.ofSeconds(5), secrets);
        var workspace = CodingTools.workspace(project, shell, terminal);
        var client = ModelClient.of(request -> {
            var transcript = request.messages();
            if (transcript.get(transcript.size() - 1) instanceof UserMessage)
                return new AssistantMessage(List.of(calls), StopReason.TOOL_USE);
            return AssistantMessage.text("Reviewed results");
        });
        var harness = new CodingAssistant().harness(client, workspace, new Confirmation(terminal, secrets));
        try (var conversation = harness.conversation()) {
            var result = conversation.prompt("Check files").result();
            assertEquals(RunResult.Status.COMPLETED, result.status());
            var results = conversation.messages().stream().filter(ToolResultMessage.class::isInstance)
                    .map(ToolResultMessage.class::cast).toList();
            assertEquals(calls.length, results.size());
            for (int i = 0; i < calls.length; i++) {
                assertEquals(calls[i].id(), results.get(i).toolCallId());
                assertEquals(result.observations().get(i).status() != SUCCESS, results.get(i).isError());
            }
            return result;
        }
    }

    private static ToolCallBlock call(String id, String name, Map<String, String> args) {
        return new ToolCallBlock(id, name, JsonObject.of(args));
    }

    @Test void readsCanShareOneDecisionWithIndividuallyReviewedChanges() throws Exception {
        Files.writeString(root.resolve("one"), "one");
        Files.writeString(root.resolve("two"), "two");
        var answers = new BufferedReader(new StringReader("yes\nno\n")) {
            @Override public String readLine() throws IOException {
                assertFalse(Files.exists(root.resolve("approved")), "All reviews precede execution");
                return super.readLine();
            }
        };
        var result = dispatch(answers,
                call("a", "read", Map.of("path", "one", "offset", "0")),
                call("b", "read", Map.of("path", "two", "offset", "0")),
                call("c", "write", Map.of("path", "approved", "content", "yes")),
                call("d", "write", Map.of("path", "denied", "content", "no")));
        assertEquals(List.of(SUCCESS, SUCCESS, SUCCESS, DENIED),
                result.observations().stream().map(Observation::status).toList());
        assertEquals("one", result.observations().get(0).text());
        assertEquals("two", result.observations().get(1).text());
        assertEquals(2, log.toString().split("Allow once", -1).length - 1);
        assertEquals("yes", Files.readString(root.resolve("approved")));
        assertFalse(Files.exists(root.resolve("denied")));
    }

    @Test void eachEditRetainsItsReviewedPreimageEvenWhenAnotherEditHasExecuted() throws Exception {
        Files.writeString(root.resolve("file"), "left right");
        var result = dispatch(new BufferedReader(new StringReader("yes\nyes\n")),
                call("a", "edit", Map.of("path", "file", "oldText", "left", "newText", "A")),
                call("b", "edit", Map.of("path", "file", "oldText", "right", "newText", "B")));
        assertEquals(SUCCESS, result.observations().get(0).status());
        assertEquals(CONFLICT, result.observations().get(1).status());
        assertEquals("A right", Files.readString(root.resolve("file")));
    }

    @Test void failingCommandIsAnErrorInHistoryAndNeverReceivesImplicitConsent() throws Exception {
        var result = dispatch(new BufferedReader(new StringReader("yes\n")),
                call("a", "shell", Map.of("command", "exit 7")),
                call("b", "shell", Map.of("command", "echo not-approved")));
        assertEquals(FAILED, result.observations().get(0).status());
        assertTrue(result.observations().get(0).text().startsWith("Exit 7"));
        assertEquals(DENIED, result.observations().get(1).status());
    }
}
