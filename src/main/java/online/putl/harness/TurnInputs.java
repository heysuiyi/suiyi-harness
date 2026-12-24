package online.putl.harness;

import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.ContextAssembler.Kind;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

/** Projects one role's environment and private run history into a single budget. */
record TurnInputs(Environment.Snapshot environment, List<Tool.Spec> tools, List<Observation> history,
                  ObservationRenderer renderer) {
    ModelRequest assemble(ContextAssembler assembler, ArtifactStore.Snapshot view, Role role,
                          String task, int turn, int maxTurns, BooleanSupplier cancelled) {
        return assemble(assembler, view, role, task, turn, maxTurns, cancelled, List.of(), UnaryOperator.identity());
    }

    ModelRequest assemble(ContextAssembler assembler, ArtifactStore.Snapshot view, Role role,
                          String task, int turn, int maxTurns, BooleanSupplier cancelled, List<Block> targets,
                          UnaryOperator<Observation> annotateIntact) {
        List<Block> instructions = environment.instructions().stream()
                .map(i -> new Block(Kind.INSTRUCTION, "@rule/" + i.source(), i.text(), 0, true)).toList();
        var inputs = new ArrayList<>(targets);
        var writable = role.writable().isEmpty() ? "" : " writable=" + new TreeSet<>(role.writable());
        inputs.add(Block.data("@turn", "turn=" + turn + "/" + maxTurns + writable, 0, true));
        if (!environment.location().isBlank()) {
            inputs.add(Block.data("@location", environment.location(), 0, true));
        }
        new TreeMap<>(environment.facts()).forEach((name, value) ->
                inputs.add(Block.data("@fact/" + name, value, 0, true)));
        for (var tool : tools) {
            inputs.add(Block.data("@tool/" + tool.name(), tool.describe(), 0, true));
        }
        // Selection prefers recent evidence. Native tool exchanges retain chronological order.
        var projected = new ArrayList<Observation>(history.size());
        var coverage = new ReadCoverage();
        for (var raw : history) {
            var output = renderer.project(raw, turn - raw.turn());
            boolean unchanged = raw.text().equals(output.text()) && raw.evidence().equals(output.evidence());
            var observation = unchanged ? annotateIntact.apply(raw)
                    : new Observation(raw.turn(), raw.version(), raw.call(), raw.status(), output.text(), output.evidence());
            projected.add(observation);
            if (unchanged && raw.evidence().size() == 1 && assembler.canReplaceRead(raw.call().name())) {
                coverage.reads.put(source(raw), raw);
            }
            boolean latest = observation.turn() == turn - 1;
            inputs.add(Block.data(source(observation), observation.describe(), observation.turn(), latest));
        }
        var context = assembler.assemble(view, role, task, instructions, inputs, coverage::select);
        var omitted = new HashSet<>(context.omitted());
        var selected = projected.stream().filter(o -> !omitted.contains(source(o))).toList();
        return new ModelRequest(turn, context, tools, selected, cancelled);
    }

    private static String source(Observation observation) {
        return "@observation/" + observation.turn();
    }

    /** One budget pass, newest first. Only a selected, unmodified read can replace another. */
    private static final class ReadCoverage {
        private record Key(String tool, String resource, String version, String representation) {}

        private final Map<String, Observation> reads = new HashMap<>();
        private final Map<Key, TreeMap<Integer, Integer>> selected = new HashMap<>();

        boolean select(Block block) {
            var read = reads.get(block.source());
            if (read == null) return true;
            var span = read.evidence().get(0);
            var key = new Key(read.call().name(), span.resource(), span.version(), span.representation());
            var ranges = selected.computeIfAbsent(key, ignored -> new TreeMap<>());
            var previous = ranges.floorEntry(span.start());
            if (previous != null && previous.getValue() >= span.end()) return false;

            // Keep maximal intervals with strictly increasing ends. Never join separate pages.
            var later = ranges.tailMap(span.start(), true);
            while (!later.isEmpty() && later.firstEntry().getValue() <= span.end()) {
                later.pollFirstEntry();
            }
            ranges.put(span.start(), span.end());
            return true;
        }
    }
}
