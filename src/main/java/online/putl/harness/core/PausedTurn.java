package online.putl.harness.core;

import online.putl.harness.approval.ToolOutcome;
import online.putl.harness.model.message.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;

/** Private decision boundary. A nonempty calls list denotes an unsettled preflight batch. */
public record PausedTurn(int turn, int maxTurns, int remainingCalls, int remainingReplans, long version,
                         boolean model, List<Observation> history, List<Tool.Call> calls) {
    public PausedTurn {
        history = List.copyOf(history);
        calls = List.copyOf(calls);
    }

    /** Preflight may already have rejected some positions. The host cannot replace those decisions. */
    public PausedTurn resolve(List<ToolOutcome> outcomes) {
        var batch = new Observation[calls.size()];
        var positions = new HashMap<String, Integer>();
        for (int i = 0; i < calls.size(); i++) positions.put(calls.get(i).id(), i);
        for (var result : history) {
            if (result.turn() == turn) batch[positions.get(result.call().id())] = result;
        }
        for (var outcome : outcomes) {
            int index = outcome.index();
            if (index >= batch.length || batch[index] != null) {
                throw new IllegalArgumentException("Unexpected or duplicate tool position");
            }
            batch[index] = new Observation(turn, version, calls.get(index), outcome.status(), outcome.text());
        }
        if (Arrays.asList(batch).contains(null)) throw new IllegalArgumentException("Missing tool result");
        var complete = new ArrayList<Observation>(history.size() + outcomes.size());
        for (var observation : history) if (observation.turn() < turn) complete.add(observation);
        Collections.addAll(complete, batch);
        return new PausedTurn(turn, maxTurns, remainingCalls, remainingReplans, version, model, complete, List.of());
    }

    public List<Observation> lastBatch() {
        int first = history.size();
        while (first > 0 && history.get(first - 1).turn() == turn) first--;
        return history.subList(first, history.size());
    }

    /** Use the original provider IDs, never the execution UUIDs or any IDs supplied by the host. */
    public List<Message> messages(List<Message> transcript, List<Observation> results) {
        if (!model) return List.of();
        if (transcript.isEmpty() || !(transcript.get(transcript.size() - 1) instanceof AssistantMessage reply)
                || reply.stopReason() != StopReason.TOOL_USE) throw new IllegalStateException("Missing pending message");
        var requests = reply.toolCalls();
        if (requests.size() != calls.size()) throw new IllegalStateException("Pending batch changed");
        var messages = new ArrayList<Message>();
        for (int i = 0; i < requests.size(); i++) {
            var request = requests.get(i);
            var call = calls.get(i);
            if (!request.name().equals(call.name()) || !request.arguments().values().equals(call.arguments())) {
                throw new IllegalStateException("Pending call changed");
            }
            messages.add(ModelTurns.result(request, results.get(i)));
        }
        return List.copyOf(messages);
    }

    @Override public String toString() { return "PausedTurn[turn=" + turn + ", calls=" + calls.size() + "]"; }
}
