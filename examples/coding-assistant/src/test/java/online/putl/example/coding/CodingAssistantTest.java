package online.putl.example.coding;

import com.sun.net.httpserver.HttpServer;
import online.putl.harness.ConversationEntry;
import online.putl.harness.ConversationStore;
import online.putl.harness.model.message.ToolResultMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class CodingAssistantTest {
    @TempDir Path temp;
    Path root, home;
    final StringWriter out = new StringWriter(), err = new StringWriter();
    final CodingAssistant.Route demo = new CodingAssistant.Route(true, null, null, "test-only-key");

    @BeforeEach void setup() throws IOException {
        root = Files.createDirectory(temp.resolve("project"));
        home = temp.resolve("history");
        Files.writeString(root.resolve("README.md"), "Known content");
    }

    private boolean run(String input, String resume, String prompt, CodingAssistant.Route route) throws IOException {
        var settings = new CodingAssistant.Options(root, route.demo, null, resume, prompt);
        var terminal = new Terminal(new BufferedReader(new StringReader(input)),
                new PrintWriter(out), new PrintWriter(err), prompt == null);
        return CodingAssistant.run(settings, terminal, route, home);
    }

    private Path history() throws IOException {
        try (var stream = Files.walk(home)) {
            return stream.filter(file -> file.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
    }

    @Test void realModelLoopPersistsAndReopensToolsWithoutReexecution() throws IOException {
        assertTrue(run("", null, "read README.md", demo));
        assertEquals("Demo · read\nKnown content\n", out.toString());
        assertTrue(err.toString().contains("→ read"));
        Path file = history();
        var log = ConversationStore.jsonl(file);
        var original = log.load().entries();
        assertEquals(4, original.size());
        assertInstanceOf(ToolResultMessage.class, ((ConversationEntry.MessageEntry) original.get(2).content()).message());
        var id = file.getFileName().toString().replace(".jsonl", "");
        assertTrue(run("ls\n/branch " + original.get(3).id() + "\n/compact prior notes\n"
                + "/history\n/tree\n/sessions\n/new\n/help\n/exit\n", id, null, demo));
        assertEquals(9, log.load().entries().size());
        assertEquals(5, log.load().branch().size());
        assertEquals(1, err.toString().lines().filter("→ read"::equals).count());
        assertTrue(err.toString().contains("Summary: prior notes"));
        assertFalse(run("", "../../unknown", "ls", demo));
    }

    @Test void treeShowsSiblingRepliesAndKeepsTheSelectedBranchAfterCompaction() throws IOException {
        assertTrue(run("/compact test\nls\nread README.md\n/exit\n", null, null, demo));
        assertTrue(err.toString().contains("No history to compact"));
        var file = history();
        var store = ConversationStore.jsonl(file);
        var initial = store.load().entries();
        var id = file.getFileName().toString().replace(".jsonl", "");
        assertTrue(run("/branch " + initial.get(3).id() + "\nfind *.md\n/compact note\n/tree\n/exit\n",
                id, null, demo));
        var tree = err.toString();
        assertTrue(tree.contains("├─   " + initial.get(7).id()), tree);
        assertTrue(tree.contains("└─ * " + store.load().entries().get(11).id()), tree);
        assertEquals(9, store.load().branch().size());
    }

    @Test void confirmationsArePerCallAndNoninteractiveModeIsReadOnly() throws IOException {
        assertTrue(run("yes\n", null, "write sample.txt | no", demo));
        assertFalse(Files.exists(root.resolve("sample.txt")));
        assertTrue(run("""
                write sample.txt | initial
                yes
                edit sample.txt | initial | changed
                no
                shell echo this-command-ran
                no
                /exit
                """, null, null, demo));
        assertEquals("initial", Files.readString(root.resolve("sample.txt")));
        assertFalse(out.toString().contains("this-command-ran"));
        assertEquals(3, err.toString().split("Allow once", -1).length - 1);
        assertFalse(run("", null, "test-only-key", demo));
        assertFalse(err.toString().contains("test-only-key"));
    }

    @Test void modelNameCannotOverrideConnectionAndIsolatesHistory() {
        var options = CodingAssistant.Options.parse(new String[]{"--model", "vendor/fast"});
        var first = new CodingAssistant.Route(false, null, options.model(), "fake-key");
        var second = new CodingAssistant.Route(false, null, "vendor/other", "fake-key");
        assertEquals("vendor/fast", first.model);
        assertEquals(first.endpoint, second.endpoint);
        assertEquals(first.key, second.key);
        assertNotEquals(first.scope(), second.scope());
        assertThrows(IllegalArgumentException.class, () -> CodingAssistant.Options.parse(
                new String[]{"--demo", "--model", "other"}));
    }

    @Test void realHttpAdapterSeesInstructionsAndToolResultAndStreamsAnswerOnce() throws Exception {
        Files.writeString(root.resolve("AGENTS.md"), "Follow the local style");
        var skills = Files.createDirectories(root.resolve(".pi/skills"));
        Files.writeString(Files.createDirectory(skills.resolve("style")).resolve("SKILL.md"),
                "---\nname: style\ndescription: Apply repo style\nrequires-tools: [read]\n---\nUse short sentences.");
        Files.writeString(Files.createDirectory(skills.resolve("build")).resolve("SKILL.md"),
                "---\nname: build\ndescription: Build the application\nrequires-tools: [shell]\n---\nCompile.");
        var requests = new ArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                var response = requests.size() == 1 ? """
                        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"s","type":"function","function":{"name":"load_skill","arguments":"{\\"name\\":\\"style\\"}"}}]},"finish_reason":"tool_calls"}]}

                        data: [DONE]

                        """ : requests.size() == 2 ? """
                        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"r","type":"function","function":{"name":"read","arguments":"{\\"path\\":\\"README.md\\",\\"offset\\":\\"0\\"}"}}]},"finish_reason":"tool_calls"}]}

                        data: [DONE]

                        """ : """
                        data: {"choices":[{"delta":{"content":"Looks "}}]}

                        data: {"choices":[{"delta":{"content":"good"},"finish_reason":"stop"}]}

                        data: {"choices":[],"usage":{"prompt_tokens":21,"completion_tokens":3}}

                        data: [DONE]

                        """;
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(response.getBytes(UTF_8));
            }
        });
        server.start();
        try {
            var route = new CodingAssistant.Route(false,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions", "test", "fake-key");
            assertTrue(run("", null, "Check project", route), err.toString());
            assertEquals(3, requests.size());
            assertTrue(requests.get(0).contains("Follow the local style"));
            assertFalse(requests.get(0).contains("\"shell\""));
            assertTrue(requests.get(0).contains("Apply repo style"));
            assertFalse(requests.get(0).contains("Build the application"));
            assertFalse(requests.get(0).contains("Use short sentences."));
            assertTrue(requests.get(1).contains("Use short sentences."));
            assertTrue(requests.get(2).contains("Known content"));
            assertFalse(String.join("", requests).contains("fake-key"));
            assertFalse(Files.readString(history()).contains("fake-key"));
            assertEquals("Looks good\n", out.toString());
            assertFalse(err.toString().contains("tokens in"));
            assertTrue(run("status\n/exit\n", null, null, route));
            assertTrue(err.toString().contains("tokens in 21 / out 3"));
            assertFalse(err.toString().contains("\u001b"));
        } finally {
            server.stop(0);
        }
    }
}
