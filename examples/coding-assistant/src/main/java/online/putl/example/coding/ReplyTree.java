package online.putl.example.coding;

import online.putl.harness.ConversationEntry;
import online.putl.harness.ConversationStore;
import online.putl.harness.model.message.AssistantMessage;

import java.util.*;
import java.util.function.Consumer;

/** Collapse tools, prompts and summaries into their nearest completed reply for terminal navigation. */
final class ReplyTree {
    private record Row(String id, String preview) {}
    private record Frame(String prefix, Iterator<Row> siblings) {}

    static void print(ConversationStore.Snapshot history, Consumer<String> out) {
        var ancestor = new HashMap<String, String>();
        var children = new HashMap<String, List<Row>>();
        for (var entry : history.entries()) {
            String parent = entry.parentId().map(ancestor::get).orElse("");
            if (!Chat.complete(entry)) {
                ancestor.put(entry.id(), parent);
                continue;
            }
            var message = ((ConversationEntry.MessageEntry) entry.content()).message();
            String text = ((AssistantMessage) message).text();
            int end = text.offsetByCodePoints(0, Math.min(text.codePointCount(0, text.length()), 80));
            String preview = text.substring(0, end).replace('\n', ' ').strip();
            children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(new Row(entry.id(), preview));
            ancestor.put(entry.id(), entry.id());
        }
        if (children.isEmpty()) { out.accept("No completed replies"); return; }
        String active = history.leafId().map(ancestor::get).orElse("");
        var stack = new ArrayDeque<Frame>();
        stack.push(new Frame("", children.get("").iterator()));
        while (!stack.isEmpty()) {
            var frame = stack.peek();
            var row = frame.siblings().next();
            boolean last = !frame.siblings().hasNext();
            if (last) stack.pop();
            out.accept(frame.prefix() + (last ? "└─ " : "├─ ") + (active.equals(row.id()) ? "* " : "  ")
                    + row.id() + " " + row.preview());
            var next = children.get(row.id());
            if (next != null) {
                // Long linear conversations should fit on screen regardless of the turn number.
                var indent = frame.prefix().length() < 30 ? frame.prefix() + (last ? "   " : "│  ") : frame.prefix();
                stack.push(new Frame(indent, next.iterator()));
            }
        }
    }
}
