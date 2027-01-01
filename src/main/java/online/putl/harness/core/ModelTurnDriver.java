package online.putl.harness.core;

import online.putl.harness.ContextAssembler;
import online.putl.harness.agent.AgentInterceptor;
import online.putl.harness.core.port.TurnCompletion;
import online.putl.harness.model.GenerationOptions;
import online.putl.harness.model.ToolDefinition;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnBudget;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.ModelRequest;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** One stage's protocol state. Private workspace inputs and execution IDs never enter model history. */
final class ModelTurnDriver implements TurnDriver {
    private final ModelClient client;
    private final RunCall run;
    private final BiConsumer<List<Message>, PausedTurn> persist;
    private final List<Message> previous;
    private final Set<Integer> settled;
    private final int budget;
    private final Map<Integer, AssistantMessage> responses = new HashMap<>();
    private final Map<String, ToolCallBlock> requests = new HashMap<>();

    private final List<AgentInterceptor> interceptors;
    private final String summary;
    private final TurnCompletion completion;
    // Non-tool messages are anchored after the preceding assistant turn. Tool results themselves
    // are drawn only from the current authorized observation rendering.
    private final NavigableMap<Integer, List<Message>> additions = new TreeMap<>();
    private int lastTurn;
    private final List<Message> pending = new ArrayList<>();
    private AssistantMessage latest;
    private ToolDefinition declaration;

    static Factory factory(ModelClient client, List<AgentInterceptor> interceptors) {
        Objects.requireNonNull(client);
        var chain = List.copyOf(interceptors);
        return (run, journal, history, budget) ->
                new ModelTurnDriver(client, run, journal, history, budget, chain);
    }

    private ModelTurnDriver(ModelClient client, RunCall run, StageJournal journal, List<Observation> history,
                            int budget, List<AgentInterceptor> interceptors) {
        this.interceptors = interceptors;
        this.summary = journal.summary;
        this.completion = journal.completion;
        this.client = client;
        this.run = run;
        this.persist = journal.persist;
        this.settled = journal.settled;
        this.previous = journal.previous;
        if (journal.resumed != null) restore(journal.active, history);
        this.budget = budget;
    }

    /** Rebuild protocol correlations from the active prompt only. No historical call goes to dispatch. */
    private void restore(List<Message> transcript, List<Observation> history) {
        int index = 0;
        for (var message : transcript.subList(1, transcript.size())) {
            if (message instanceof AssistantMessage answer && answer.stopReason() == StopReason.TOOL_USE
                    && answer.toolCalls().stream().anyMatch(c -> completion.reserved(c.name()))) {
                lastTurn++;
                remember(AssistantMessage.text(answer.text()));
                continue;
            }
            if (message instanceof UserMessage || message instanceof AssistantMessage answer && answer.stopReason() == StopReason.STOP) {
                if (message instanceof AssistantMessage) lastTurn++;
                remember(message);
            }
            if (!(message instanceof AssistantMessage reply) || reply.stopReason() != StopReason.TOOL_USE) continue;
            int turn = history.get(index).turn();
            lastTurn = turn;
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
    }

    @Override public boolean usesModel() { return true; }

    @Override public TurnRequest prepare(TurnRequest turn, TurnBudget limits) {
        var input = ModelRequest.builder();
        run.model().or(client::defaultModel).ifPresent(input::model);
        run.options().ifPresent(input::options);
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
        if (limits.maxCallsThisTurn() > 0) turn.tools().forEach(tool -> input.tool(tool.definition()));

        // Only whole exchanges selected by the workspace may return. Use their current, authorized rendering.
        var exchanges = new TreeMap<Integer, List<Message>>();
        long remaining = (long) budget - turn.context().cost();
        for (var observation : turn.observations()) {
            int number = observation.turn();
            var batch = exchanges.computeIfAbsent(number, ignored -> new ArrayList<>());
            if (batch.isEmpty()) {
                var reply = responses.get(number);
                batch.add(reply);
                remaining -= ModelHistory.answerUnits(reply);
            }
            batch.add(result(observation));
        }
        for (var entry : additions.entrySet()) {
            for (var message : entry.getValue()) remaining -= ModelHistory.units(message);
            exchanges.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>()).addAll(entry.getValue());
        }
        if (remaining < 0) throw new ContextAssembler.BudgetExceeded("assistant content");
        if (summary != null && summary.length() <= remaining) {
            data.add(0, TextBlock.of(summary));
            remaining -= summary.length();
        }
        input.messages(ModelHistory.select(previous, settled, remaining));
        if (task != null) data.add(task);
        input.message(new UserMessage(data));
        exchanges.values().forEach(input::messages);
        var request = input.build();
        for (var interceptor : interceptors) {
            request = Objects.requireNonNull(interceptor.prepareRequest(request, limits));
        }
        if (request.model().isEmpty() && client.defaultModel().isPresent()) {
            request = new ModelRequest(client.defaultModel(), request.messages(), request.tools(), request.options());
        }
        declaration = null;
        if (completion != TurnCompletion.NONE
                && request.options().toolChoice().orElse(GenerationOptions.ToolChoice.AUTO) == GenerationOptions.ToolChoice.AUTO
                && request.options().responseFormat().orElse(GenerationOptions.ResponseFormat.TEXT) == GenerationOptions.ResponseFormat.TEXT
                && request.model().map(client::capabilities).orElseGet(client::capabilities).textWithToolCall()) {
            declaration = completion.declaration(turn).orElse(null);
        }
        if (declaration != null) {
            var tools = new ArrayList<>(request.tools());
            tools.add(declaration);
            request = new ModelRequest(request.model(), request.messages(), tools, request.options());
        }
        return turn.withModelInput(request);
    }

    @Override public Optional<TurnRequest> withoutDeclaration(TurnRequest turn) {
        if (declaration == null) return Optional.empty();
        var input = turn.modelInput().orElseThrow();
        var tools = input.tools().stream().filter(tool -> tool != declaration).toList();
        declaration = null;
        return Optional.of(turn.withModelInput(new ModelRequest(input.model(), input.messages(), tools, input.options())));
    }

    @Override public void beforeGeneration(String task, boolean first) {
        if (first) append(List.of(UserMessage.text(task)), null);
        if (!pending.isEmpty()) {
            append(List.copyOf(pending), null);
            pending.clear();
        }
    }

    private void append(List<Message> messages, PausedTurn position) {
        persist.accept(messages, position);
        run.appendAll(messages);
    }

    @Override public Supplier<Response> generate(TurnRequest turn, TurnBudget limits, Consumer<String> text) {
        var reply = run.generate(client.generate(turn.modelInput().orElseThrow()).onText(text));
        return () -> {
            responses.put(turn.turn(), reply);
            latest = reply;
            lastTurn = turn.turn();
            append(List.of(reply), null);
            return switch (reply.stopReason()) {
                case STOP -> new Proposed(new Decision.Finish(reply.text()));
                case LENGTH -> new Stopped(RunResult.Status.TRUNCATED, "Model response truncated");
                case ABORTED -> new Stopped(RunResult.Status.CANCELLED, "Model generation aborted");
                case ERROR -> new Stopped(RunResult.Status.MODEL_FAILED, "Model request failed");
                case TOOL_USE -> decode(turn, reply);
            };
        };
    }

    private Response decode(TurnRequest turn, AssistantMessage reply) {
        var calls = reply.toolCalls();
        if (calls.stream().anyMatch(c -> completion.reserved(c.name()))) {
            var call = calls.get(0);
            if (declaration == null || !call.name().equals(declaration.name()) || calls.size() != 1
                    || call.argumentsError().isPresent() || reply.text().isBlank()) {
                return new Stopped(RunResult.Status.REJECTED, "Invalid completion declaration");
            }
            completion.propose(call.arguments());
            append(List.of(ToolResultMessage.success(call, "Declaration received")), null);
            return new Proposed(new Decision.Finish(reply.text()));
        }
        try {
            var actions = tools(turn, reply);
            return new Proposed(actions.size() == 1 ? actions.get(0) : new Decision.Batch(actions));
        } catch (IllegalArgumentException invalid) {
            return new Stopped(RunResult.Status.REJECTED, "Invalid tool request");
        }
    }

    @Override public boolean continueAfter(Decision.Finish finish) {
        String next = run.steerNext();
        if (next == null) next = run.followUpNext();
        if (next == null) {
            for (var interceptor : interceptors) {
                next = interceptor.followUp(latest).orElse(null);
                if (next != null) break;
            }
        }
        if (next == null) return false;
        completion.discard();
        remember(latest.stopReason() == StopReason.STOP ? latest : AssistantMessage.text(latest.text()));
        queue(next);
        return true;
    }

    private void remember(Message message) {
        additions.computeIfAbsent(lastTurn, ignored -> new ArrayList<>()).add(message);
    }

    private void queue(String text) {
        var message = UserMessage.text(text);
        remember(message);
        pending.add(message);
    }

    /** Decode and validate the complete batch before any handler can run. */
    List<Decision.Use> tools(TurnRequest turn, AssistantMessage response) {
        var uses = new ArrayList<Decision.Use>();
        for (var request : response.toolCalls()) {
            if (request.argumentsError().isPresent()) throw new IllegalArgumentException("Malformed tool arguments");
            var sent = turn.modelInput().orElseThrow();
            for (var tool : turn.tools()) {
                if (!tool.name().equals(request.name())) continue;
                if (sent.options().toolChoice().orElse(null) == GenerationOptions.ToolChoice.NONE
                        || sent.tools().stream().noneMatch(t -> t.name().equals(request.name()))
                        || !tool.wellTyped(request.arguments())) {
                    throw new IllegalArgumentException("Arguments do not match " + tool.name());
                }
            }
            // Provider IDs may repeat on a later turn. Receipts and resource bindings need a fresh identity.
            var execution = new Tool.Call(UUID.randomUUID().toString(), request.name(), request.arguments());
            requests.put(execution.id(), request);
            uses.add(new Decision.Use(execution));
        }
        return List.copyOf(uses);
    }

    @Override public void observed(List<Observation> batch, PausedTurn position) {
        if (!batch.isEmpty()) append(batch.stream().<Message>map(this::result).toList(), position);
        String next = run.steerNext();
        if (next != null) queue(next);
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
