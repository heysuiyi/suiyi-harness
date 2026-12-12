package online.putl.harness;

import java.util.Map;
import java.util.Objects;

/** A single turn. The host controls scheduling, retries and termination. */
public final class AgentRuntime {
    @FunctionalInterface
    public interface Actor {
        Map<String, String> propose(ContextAssembler.Context context);
    }

    public record Turn(ContextAssembler.Context context, long committedVersion) {}

    private final Workspace workspace;
    private final ContextAssembler assembler;

    public AgentRuntime(Workspace workspace, ContextAssembler assembler) {
        this.workspace = Objects.requireNonNull(workspace);
        this.assembler = Objects.requireNonNull(assembler);
    }

    public ContextAssembler.Context prepare(Role role, String task) {
        return assembler.assemble(workspace.view(role), role, task);
    }

    public Turn run(Role role, String task, Actor actor) {
        var context = prepare(role, task);
        var changes = Map.copyOf(actor.propose(context));
        return new Turn(context, workspace.commit(context.version(), role, changes));
    }
}
