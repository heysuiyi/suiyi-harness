package online.putl.harness.client;

import online.putl.harness.ContextAssembler;
import online.putl.harness.model.ModelRequest;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;
import java.util.function.BooleanSupplier;

/** Structured tools and observations are projections of the budgeted context, not extra inputs. */
public record TurnRequest(int turn, ContextAssembler.Context context, List<Tool.Spec> tools,
                          List<Observation> observations, BooleanSupplier cancelled, ModelResources resources,
                          Optional<ModelRequest> modelInput) {
    public TurnRequest {
        if (turn < 1) throw new IllegalArgumentException("Invalid turn");
        Objects.requireNonNull(context);
        tools = List.copyOf(tools);
        observations = List.copyOf(observations);
        Objects.requireNonNull(cancelled);
        Objects.requireNonNull(resources);
        Objects.requireNonNull(modelInput);
    }

    public TurnRequest(int turn, ContextAssembler.Context context, List<Tool.Spec> tools,
                       List<Observation> observations, BooleanSupplier cancelled, ModelResources resources) {
        this(turn, context, tools, observations, cancelled, resources, Optional.empty());
    }

    public TurnRequest(int turn, ContextAssembler.Context context, List<Tool.Spec> tools,
                       List<Observation> observations, BooleanSupplier cancelled) {
        this(turn, context, tools, observations, cancelled, ModelResources.EMPTY);
    }

    /** The exact outbound input is available to authorization and window estimation before generation. */
    public TurnRequest withModelInput(ModelRequest input) {
        return new TurnRequest(turn, context, tools, observations, cancelled, resources, Optional.of(input));
    }

    /** Use alongside native tool definitions and exchanges to avoid sending them twice. */
    public List<ContextAssembler.Block> messages() {
        return context.blocks().stream()
                .filter(b -> !b.source().startsWith("@tool/") && !b.source().startsWith("@observation/"))
                .toList();
    }

    /** Exact payload of an intact, selected resource read. Never infer provenance from tool text alone. */
    public Optional<String> sourceText(String callId) {
        String token = resources.sources().get(callId);
        if (token == null) return Optional.empty();
        String prefix = "source=" + token + "\n";
        for (var observation : observations) {
            if (observation.status() == Observation.Status.SUCCESS && observation.call().id().equals(callId)
                    && observation.text().startsWith(prefix)) {
                return Optional.of(observation.text().substring(prefix.length()));
            }
        }
        return Optional.empty();
    }
}
