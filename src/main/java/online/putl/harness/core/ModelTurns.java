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
import java.util.function.Consumer;

/** One stage's protocol state. Private workspace inputs and execution IDs never enter model history. */
final class ModelTurns {
    private final ModelClient client;
    private final RunCall run;
    private final List<Message> previous;
    private final int budget;
    private final Map<Integer, AssistantMessage> responses = new HashMap<>();
    private final Map<String, ToolCallBlock> requests = new HashMap<>();

    ModelTurns(ModelClient client, RunCall run, List<Message> previous, int budget) {
        this.client = client;
        this.run = run;
        this.previous = previous;
        this.budget = budget;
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
        input.messages(ModelHistory.select(previous, remaining));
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

    AssistantMessage generate(TurnRequest turn, String task, Consumer<String> text) {
        if (turn.turn() == 1) run.append(UserMessage.text(task));
        var response = run.generate(client.generate(turn.modelInput().orElseThrow()).onText(text));
        responses.put(turn.turn(), response);
        run.append(response);
        return response;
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

    void observed(List<Observation> batch) { run.appendAll(batch.stream().map(this::result).toList()); }

    private ToolResultMessage result(Observation observation) {
        var request = requests.get(observation.call().id());
        return observation.status() == Observation.Status.SUCCESS
                ? ToolResultMessage.success(request, observation.text())
                : ToolResultMessage.error(request, observation.text());
    }
}
