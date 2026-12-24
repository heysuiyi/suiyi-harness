package online.putl.harness.client;

import online.putl.harness.ContextAssembler;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** Structured tools and observations are projections of the budgeted context, not extra inputs. */
public record ModelRequest(int turn, ContextAssembler.Context context, List<Tool.Spec> tools,
                           List<Observation> observations, BooleanSupplier cancelled, ModelResources resources) {
    public ModelRequest {
        if (turn < 1) throw new IllegalArgumentException("Invalid turn");
        Objects.requireNonNull(context);
        tools = List.copyOf(tools);
        observations = List.copyOf(observations);
        Objects.requireNonNull(cancelled);
        Objects.requireNonNull(resources);
    }

    public ModelRequest(int turn, ContextAssembler.Context context, List<Tool.Spec> tools,
                        List<Observation> observations, BooleanSupplier cancelled) {
        this(turn, context, tools, observations, cancelled, ModelResources.EMPTY);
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
        return observations.stream()
                .filter(o -> o.call().id().equals(callId) && o.status() == Observation.Status.SUCCESS)
                .map(Observation::text)
                .filter(text -> text.startsWith(prefix))
                .map(text -> text.substring(prefix.length()))
                .findFirst();
    }
}
