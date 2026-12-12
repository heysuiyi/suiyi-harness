package online.putl.harness.observability;

import online.putl.harness.ContextAssembler;
import online.putl.harness.client.ModelRequest;

import java.util.List;

/** Records sources and cost without copying prompt contents or tool arguments. */
public record InputTrace(int turn, long version, int cost, List<String> selected, List<String> omitted) {
    public InputTrace {
        selected = List.copyOf(selected);
        omitted = List.copyOf(omitted);
    }

    public static InputTrace from(ModelRequest request) {
        var context = request.context();
        return new InputTrace(request.turn(), context.version(), context.cost(),
                context.blocks().stream().map(ContextAssembler.Block::source).toList(), context.omitted());
    }
}
