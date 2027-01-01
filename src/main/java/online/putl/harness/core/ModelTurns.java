package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnBudget;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.ModelRequest;
import online.putl.harness.model.ToolDefinition;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** One stage's protocol state. Private workspace inputs and execution IDs never enter model history. */
final class ModelTurns {
    private final ModelClient client;
    private final RunCall run;
    private final BiConsumer<List<Message>, PausedTurn> persist;
    private final List<Message> previous;
    private final Set<Integer> settled;
    private final int budget;
    private final Map<Integer, AssistantMessage> responses = new HashMap<>();
    private final Map<String, ToolCallBlock> requests = new HashMap<>();

    ModelTurns(ModelClient client, RunCall run, StageJournal journal, List<Observation> history, int budget) {
        this.client = client;
        this.run = run;
        this.persist = journal.persist;
        this.settled = journal.settled;
        this.previous = journal.resumed == null ? journal.previous : restore(journal.previous, history);
        this.budget = budget;
    }

    /** Rebuild protocol correlations from the active prompt only. No historical call goes to dispatch. */
    private List<Message> restore(List<Message> transcript, List<Observation> history) {
        int start = transcript.size() - 1;
        while (start >= 0 && !(transcript.get(start) instanceof UserMessage)) start--;
        if (start < 0) throw new IllegalStateException("Missing original prompt");
        int index = 0;
        for (var message : transcript.subList(start + 1, transcript.size())) {
            if (!(message instanceof AssistantMessage reply) || reply.stopReason() != StopReason.TOOL_USE) continue;
            int turn = history.get(index).turn();
            responses.put(turn, reply);
            for (var block : reply.toolCalls()) {
                var observation = history.get(index++);
                if (observation.turn() != turn || !observation.call().name().equals(block.name())) {
                    throw new IllegalStateException("Tool history changed");
                }
                requests.put(observation.call().id(), block);
            }
        }
        if (index != history.size()) throw new IllegalStateException("Incomplete tool history");
        return transcript.subList(0, start);
    }

    TurnRequest prepare(TurnRequest turn, TurnBudget limits) {
        var input = ModelRequest.builder();
        client.defaultModel().ifPresent(input::model);
        var data = new ArrayList<DataBlock>();
        var instructions = new StringJoiner("\n\n");
        TextBlock task = null;
        for (var block : turn.messages()) {
            switch (block.kind()) {
                case INSTRUCTION -> instructions.add(block.text());
                case TASK -> task = TextBlock.of(block.text());
                case DATA -> {
                    if (block.source().equals("@turn")) instructions.add(block.text());
                    else data.add(TextBlock.of(block.source() + "\n" + block.text()));
                }
            }
        }
        if (instructions.length() > 0) input.system(instructions.toString());
        if (limits.maxCallsThisTurn() > 0) turn.tools().forEach(tool -> input.tool(definition(tool)));

        // Only whole exchanges selected by the workspace may return. Use their current, authorized rendering.
        var exchanges = new ArrayList<Message>();
        int lastTurn = 0;
        long remaining = (long) budget - turn.context().cost();
        for (var observation : turn.observations()) {
            if (lastTurn != observation.turn()) {
                lastTurn = observation.turn();
                var reply = responses.get(lastTurn);
                exchanges.add(reply);
                remaining -= ModelHistory.answerUnits(reply);
            }
            exchanges.add(result(observation));
        }
        if (remaining < 0) throw new ContextAssembler.BudgetExceeded("assistant content");
        input.messages(ModelHistory.select(previous, settled, remaining));
        if (task != null) data.add(task);
        input.message(new UserMessage(data)).messages(exchanges);
        return turn.withModelInput(input.build());
    }

    private static ToolDefinition definition(Tool.Spec spec) {
        var properties = new LinkedHashMap<String, Object>();
        spec.parameters().forEach((key, description) ->
                properties.put(key, Map.of("type", "string", "description", description)));
        return ToolDefinition.of(spec.name(), spec.description(), Map.of("type", "object",
                "properties", properties, "required", List.copyOf(properties.keySet()), "additionalProperties", false));
    }

    void start(String task) { append(List.of(UserMessage.text(task)), null); }

    private void append(List<Message> messages, PausedTurn position) {
        persist.accept(messages, position);
        run.appendAll(messages);
    }

    AssistantMessage generate(TurnRequest turn, Consumer<String> text) {
        return run.generate(client.generate(turn.modelInput().orElseThrow()).onText(text));
    }

    void received(int turn, AssistantMessage response) {
        responses.put(turn, response);
        append(List.of(response), null);
    }

    /** Translate an entire batch before any handler can run. A parsed JSON number is never a string argument. */
    List<Decision.Use> tools(AssistantMessage response) {
        var uses = new ArrayList<Decision.Use>();
        for (var request : response.toolCalls()) {
            var arguments = new LinkedHashMap<String, String>();
            if (request.argumentsError().isPresent()) throw new IllegalArgumentException("Malformed tool arguments");
            for (var field : request.arguments().values().entrySet()) {
                if (!(field.getValue() instanceof String value)) {
                    throw new IllegalArgumentException("Expected a string tool argument");
                }
                arguments.put(field.getKey(), value);
            }
            // Provider IDs may repeat on a later turn. Receipts and resource bindings need a fresh identity.
            var execution = new Tool.Call(UUID.randomUUID().toString(), request.name(), arguments);
            requests.put(execution.id(), request);
            uses.add(new Decision.Use(execution));
        }
        return List.copyOf(uses);
    }

    void observed(List<Observation> batch, PausedTurn position) {
        if (!batch.isEmpty()) append(batch.stream().<Message>map(this::result).toList(), position);
    }

    private ToolResultMessage result(Observation observation) {
        return result(requests.get(observation.call().id()), observation);
    }

    static ToolResultMessage result(ToolCallBlock request, Observation observation) {
        return observation.status() == Observation.Status.SUCCESS
                ? ToolResultMessage.success(request, observation.text())
                : ToolResultMessage.error(request, observation.text());
    }
}
