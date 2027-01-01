package online.putl.example.coding;

import online.putl.harness.Conversation;
import online.putl.harness.ConversationEntry;
import online.putl.harness.ConversationStore;
import online.putl.harness.Harness;
import online.putl.harness.core.RunCall;
import online.putl.harness.core.RunResult;
import online.putl.harness.model.content.TextBlock;
import online.putl.harness.model.message.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

record Chat(Harness harness, Terminal terminal, Project project, Secrets secrets, String model) {
    private static final String HELP = """
            /new             Start a new conversation
            /sessions        List saved IDs for this project, endpoint and model
            /resume ID       Open a saved conversation
            /history         Show current transcript and branch points
            /tree            Show reply branches and mark the active reply (*)
            /branch ID       Continue after a completed reply (files are not rolled back)
            /compact TEXT    Supply a summary and keep the last exchange
            /help  /exit
            """;

    boolean run(CodingAssistant.Options options, Path home, String route) throws IOException {
        String scope = project.root() + "\n" + route;
        Path folder = Files.createDirectories(home.resolve(UUID.nameUUIDFromBytes(scope.getBytes(UTF_8)).toString()));
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) throw new IOException("Invalid history directory");
        if (folder.getFileSystem().supportedFileAttributeViews().contains("posix"))
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        String id = options.resume();
        if (id != null && !saved(folder, id)) {
            terminal.log("Unknown session in this project, endpoint and model");
            return false;
        }
        if (options.prompt() == null) {
            terminal.log("Coding assistant · " + model + " · " + project.root() + " · /help");
            if (options.demo()) terminal.log("Offline demo · ls [PATH], read PATH, grep TEXT, find GLOB, skill NAME, write PATH | TEXT, edit PATH | OLD | NEW, shell COMMAND");
            if (!terminal.interactive()) terminal.log("Read-only input");
        }
        while (true) {
            if (id == null) id = UUID.randomUUID().toString();
            terminal.log("Session " + id);
            var store = ConversationStore.jsonl(folder.resolve(id + ".jsonl"));
            try (var chat = harness.conversation(store)) {
                if (options.prompt() != null) return submit(chat, options.prompt());
                while (true) {
                    String input = terminal.ask("> ");
                    if (input == null || input.equals("/exit")) return true;
                    if (input.isBlank()) continue;
                    if (input.equals("/new")) { id = null; break; }
                    if (input.startsWith("/resume ")) {
                        String requested = input.substring(8).strip();
                        if (!saved(folder, requested)) { terminal.log("Unknown session"); continue; }
                        id = requested;
                        break;
                    }
                    if (!input.startsWith("/")) submit(chat, input);
                    else command(input, chat, store, folder);
                }
            }
        }
    }

    private static boolean saved(Path folder, String id) {
        return id.matches("[0-9a-f-]{36}") && Files.isRegularFile(folder.resolve(id + ".jsonl"), NOFOLLOW_LINKS);
    }

    private void command(String input, Conversation chat, ConversationStore store, Path folder) throws IOException {
        String[] parts = input.split(" ", 2);
        String arg = parts.length == 2 ? parts[1].strip() : "";
        switch (parts[0]) {
            case "/sessions" -> {
                try (var files = Files.list(folder)) {
                    files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".jsonl"))
                            .map(name -> name.substring(0, name.length() - 6)).filter(id -> saved(folder, id))
                            .sorted().forEach(terminal::log);
                }
            }
            case "/history" -> store.load().branch().forEach(entry -> {
                if (entry.content() instanceof ConversationEntry.MessageEntry item) {
                    if (item.message() instanceof UserMessage user) {
                        terminal.log("You: " + ((TextBlock) user.content().get(0)).text());
                    } else if (item.message() instanceof AssistantMessage reply) {
                        if (complete(entry)) terminal.log("Reply " + entry.id() + "\n" + reply.text());
                        reply.toolCalls().forEach(call -> terminal.log("  → " + call.name()));
                    } else if (item.message() instanceof ToolResultMessage result) {
                        terminal.log("  ← " + result.toolName() + (result.isError() ? " failed" : " done"));
                    }
                } else if (entry.content() instanceof ConversationEntry.Compaction c) {
                    terminal.log("Summary: " + c.summary());
                }
            });
            case "/tree" -> ReplyTree.print(store.load(), terminal::log);
            case "/branch" -> {
                if (chat.entries().stream().noneMatch(e -> e.id().equals(arg) && complete(e))) {
                    terminal.log("Expected a completed reply ID from /tree");
                    return;
                }
                chat.branch(arg);
                terminal.log("Continuing after " + arg + ". Project files are unchanged.");
            }
            case "/compact" -> {
                if (arg.isBlank() || !safe(arg)) { terminal.log("Provide a non-sensitive summary"); return; }
                if (store.load().entries().isEmpty()) { terminal.log("No history to compact"); return; }
                chat.compact(arg, 1);
                terminal.log("Summary recorded. Full local history retained.");
            }
            default -> terminal.log(HELP);
        }
    }

    static boolean complete(ConversationEntry entry) {
        return entry.content() instanceof ConversationEntry.MessageEntry item
                && item.message() instanceof AssistantMessage reply && reply.stopReason() == StopReason.STOP;
    }

    private boolean safe(String text) {
        try { secrets.check(text); return true; }
        catch (IOException sensitive) { return false; }
    }

    private boolean submit(Conversation chat, String prompt) {
        if (!safe(prompt)) { terminal.log("Possible credentials. Prompt withheld."); return false; }
        var call = chat.prompt(prompt);
        var shutdown = new Thread(call::cancel, "assistant-cancel");
        Runtime.getRuntime().addShutdownHook(shutdown);
        try {
            var streamed = new StringBuilder();
            var result = call.onText(chunk -> {
                streamed.append(chunk);
                terminal.stream(chunk);
            }).onEvent(event -> {
                if (event instanceof RunCall.TurnStarted turn && terminal.interactive())
                    terminal.log("Turn " + turn.turn());
                if (!(event instanceof RunCall.MessageAdded added)) return;
                if (added.message() instanceof AssistantMessage message && message.hasToolCalls()) {
                    if (!streamed.isEmpty()) { terminal.stream("\n"); streamed.setLength(0); }
                    message.toolCalls().forEach(tool -> terminal.log("→ " + tool.name()));
                }
                if (added.message() instanceof ToolResultMessage tool) {
                    String state = " done";
                    if (tool.isError()) {
                        var reason = ((TextBlock) tool.content().get(0)).text().lines().findFirst().orElse("Tool failed");
                        state = " failed · " + reason.substring(0, Math.min(160, reason.length()));
                    }
                    terminal.log("← " + tool.toolName() + state);
                }
            }).result();
            if (result.status() != RunResult.Status.COMPLETED) {
                if (!streamed.isEmpty()) terminal.stream("\n");
                terminal.log("Stopped · " + result.status());
                return false;
            }
            if (streamed.isEmpty()) terminal.stream(result.message());
            terminal.stream("\n");
            if (terminal.interactive()) status(call);
            return true;
        } catch (CancellationException cancelled) {
            terminal.log("Cancelled");
            return false;
        } finally {
            try { Runtime.getRuntime().removeShutdownHook(shutdown); }
            catch (IllegalStateException ignored) { /* JVM is already shutting down. */ }
        }
    }

    private void status(RunCall call) {
        var replies = call.messages().stream().filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast).toList();
        var input = replies.stream().flatMapToLong(m -> m.usage().inputTokens().stream()).summaryStatistics();
        var output = replies.stream().flatMapToLong(m -> m.usage().outputTokens().stream()).summaryStatistics();
        String tokens = input.getCount() == 0 && output.getCount() == 0 ? ""
                : " · tokens in " + (input.getCount() < replies.size() ? "?" : input.getSum())
                + " / out " + (output.getCount() < replies.size() ? "?" : output.getSum());
        terminal.log("[" + model + " · " + replies.size() + " model calls" + tokens + "]");
    }
}
