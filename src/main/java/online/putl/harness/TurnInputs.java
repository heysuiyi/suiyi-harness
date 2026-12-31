package online.putl.harness;

import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.ContextAssembler.Kind;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

/** Projects one role's environment and private run history into a single budget. */
record TurnInputs(Environment.Snapshot environment, List<Tool.Spec> tools, List<Observation> history,
                  ObservationRenderer renderer) {
    ModelRequest assemble(ContextAssembler assembler, ArtifactStore.Snapshot view, Role role,
                          String task, int turn, int maxTurns, BooleanSupplier cancelled) {
        return assemble(assembler, view, role, task, turn, maxTurns, cancelled, List.of(), UnaryOperator.identity(), "");
    }

    ModelRequest assemble(ContextAssembler assembler, ArtifactStore.Snapshot view, Role role,
                          String task, int turn, int maxTurns, BooleanSupplier cancelled, List<Block> targets,
                          UnaryOperator<Observation> annotateIntact, String limits) {
        List<Block> instructions = environment.instructions().stream()
                .map(i -> new Block(Kind.INSTRUCTION, "@rule/" + i.source(), i.text(), 0, true)).toList();
        var inputs = new ArrayList<List<Block>>();
        targets.forEach(block -> inputs.add(List.of(block)));
        var writable = role.writable().isEmpty() ? "" : " writable=" + new TreeSet<>(role.writable());
        inputs.add(required("@turn", "turn=" + turn + "/" + maxTurns + writable + limits));
        if (!environment.location().isBlank()) inputs.add(required("@location", environment.location()));
        new TreeMap<>(environment.facts()).forEach((name, value) -> inputs.add(required("@fact/" + name, value)));
        for (var tool : tools) inputs.add(required("@tool/" + tool.name(), tool.describe()));

        // Selection prefers recent evidence. Native tool exchanges retain chronological order.
        var projected = new LinkedHashMap<String, Observation>();
        var coverage = new ReadCoverage();
        for (int start = 0; start < history.size();) {
            int origin = history.get(start).turn();
            int end = start + 1;
            while (end < history.size() && history.get(end).turn() == origin) end++;
            var group = new ArrayList<Block>(end - start);
            for (int i = start; i < end; i++) {
                var raw = history.get(i);
                var source = "@observation/" + origin + (end - start == 1 ? "" : "/" + (i - start));
                var output = renderer.project(raw, turn - origin);
                boolean intact = raw.text().equals(output.text()) && raw.evidence().equals(output.evidence());
                var observation = intact ? annotateIntact.apply(raw) : new Observation(origin, raw.version(),
                        raw.call(), raw.status(), output.text(), output.evidence());
                projected.put(source, observation);
                if (intact && raw.evidence().size() == 1 && assembler.canReplaceRead(raw.call().name())) {
                    coverage.reads.put(source, raw);
                }
                group.add(Block.data(source, observation.describe(), origin, origin == turn - 1));
            }
            inputs.add(group);
            start = end;
        }
        var context = assembler.assemble(view, role, task, instructions, inputs, coverage::select);
        context.omitted().forEach(projected::remove);
        return new ModelRequest(turn, context, tools, List.copyOf(projected.values()), cancelled);
    }

    private static List<Block> required(String source, String text) {
        return List.of(Block.data(source, text, 0, true));
    }

    /** One budget pass, newest first. Only a selected, unmodified read can replace another. */
    private static final class ReadCoverage {
        private record Key(String tool, String resource, String version, String representation) {}

        private final Map<String, Observation> reads = new HashMap<>();
        private final Map<Key, TreeMap<Integer, Integer>> selected = new HashMap<>();

        boolean select(List<Block> group) {
            // The group fits. Only discard it when every member is already covered.
            boolean keep = false;
            for (var block : group) {
                var read = reads.get(block.source());
                if (read == null || record(read)) keep = true;
            }
            return keep;
        }

        private boolean record(Observation read) {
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
