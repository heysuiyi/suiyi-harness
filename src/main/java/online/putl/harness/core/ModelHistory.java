package online.putl.harness.core;

import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;

import java.util.*;

/** Select the newest complete prompts as units. The store always keeps the original messages. */
final class ModelHistory {
    private ModelHistory() {}

    static List<Message> select(List<Message> messages, Set<Integer> settled, long remaining) {
        var selected = new ArrayDeque<List<Message>>();
        int end = messages.size();
        for (int i = end - 1; i >= 0; i--) {
            if (!(messages.get(i) instanceof UserMessage)) continue;
            // Keep failed attempts in the transcript, not in a successful retry's provider input.
            var prompt = messages.subList(i, end).stream().filter(m -> !failed(m)).toList();
            int last = end;
            while (last > i && failed(messages.get(last - 1))) last--;
            end = i;
            if (!complete(prompt, settled.contains(last))) continue;
            for (var message : prompt) remaining -= units(message);
            if (remaining < 0) break;
            selected.addFirst(prompt);
        }
        return selected.stream().flatMap(List::stream).toList();
    }

    // Stop at the prompt boundary. Never fabricate a result for a paused or uncertain write.
    private static boolean failed(Message message) {
        return message instanceof AssistantMessage reply
                && (reply.stopReason() == StopReason.ERROR || reply.stopReason() == StopReason.ABORTED);
    }

    private static boolean complete(List<Message> prompt, boolean settled) {
        if (prompt.size() < 2) return false;
        int pending = 0;
        for (int i = 1; i < prompt.size(); i++) {
            var message = prompt.get(i);
            if (message instanceof ToolResultMessage) {
                if (--pending < 0) return false;
            } else if (message instanceof AssistantMessage reply && pending == 0) {
                if (reply.stopReason() == StopReason.STOP) return i == prompt.size() - 1;
                if (reply.stopReason() != StopReason.TOOL_USE) return false;
                for (var call : reply.toolCalls()) {
                    if (call.argumentsError().isPresent()) return false;
                    pending++;
                }
            } else return false;
        }
        // Results that never reached a final reply may have been withheld at the send boundary.
        return settled && pending == 0 && prompt.get(prompt.size() - 1) instanceof ToolResultMessage;
    }

    // The current workspace already counts the tool arguments and rendered result in its selection.
    static long answerUnits(AssistantMessage reply) {
        long units = 0;
        for (var block : reply.content()) {
            if (block instanceof TextBlock text) units += text.text().length();
            if (block instanceof ReasoningSummaryBlock summary) units += summary.summary().length();
        }
        return units;
    }

    private static long units(Message message) {
        if (message instanceof AssistantMessage reply) {
            long units = answerUnits(reply);
            for (var call : reply.toolCalls()) {
                units += (long) call.id().length() + call.name().length() + call.arguments().values().toString().length();
            }
            return units;
        }
        var content = message instanceof UserMessage user ? user.content() : ((ToolResultMessage) message).content();
        long units = 0;
        for (var block : content) {
            units += block instanceof TextBlock text ? text.text().length() : ((ImageBlock) block).data().length();
        }
        return units;
    }
}
