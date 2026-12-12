package online.putl.harness;

import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.ContextAssembler.Kind;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;

/** Projects one role's environment and private run history into a single budget. */
record TurnInputs(Environment.Snapshot environment, List<Tool.Spec> tools, List<Observation> history) {
    ModelRequest assemble(ContextAssembler assembler, Workspace.Snapshot view, Role role,
                          String task, int turn, int maxTurns, BooleanSupplier cancelled) {
        List<Block> instructions = environment.instructions().stream()
                .map(i -> new Block(Kind.INSTRUCTION, "@rule/" + i.source(), i.text(), 0, true)).toList();
        var inputs = new ArrayList<Block>();
        inputs.add(Block.data("@turn", "turn=" + turn + "/" + maxTurns + " workspaceVersion=" + view.version()
                + " writable=" + new TreeSet<>(role.writable()), 0, true));
        if (!environment.location().isBlank()) {
            inputs.add(Block.data("@location", environment.location(), 0, true));
        }
        new TreeMap<>(environment.facts()).forEach((name, value) ->
                inputs.add(Block.data("@fact/" + name, value, 0, true)));
        for (var tool : tools) {
            inputs.add(Block.data("@tool/" + tool.name(), tool.describe(), 0, true));
        }
        // Selection prefers recent evidence. Native tool exchanges retain chronological order.
        for (var observation : history) {
            boolean latest = observation.turn() == turn - 1;
            inputs.add(Block.data(source(observation), observation.describe(), observation.turn(), latest));
        }
        var context = assembler.assemble(view, role, task, instructions, inputs);
        var omitted = new HashSet<>(context.omitted());
        var selected = history.stream().filter(o -> !omitted.contains(source(o))).toList();
        return new ModelRequest(turn, context, tools, selected, cancelled);
    }

    private static String source(Observation observation) {
        return "@observation/" + observation.turn();
    }
}
