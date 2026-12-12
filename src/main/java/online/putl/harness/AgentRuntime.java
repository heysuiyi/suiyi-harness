package online.putl.harness;

import online.putl.harness.client.ModelClient;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.Map;
import java.util.Objects;

/** Entry point for both single-turn proposals and isolated multi-turn runs. */
public final class AgentRuntime {
    @FunctionalInterface
    public interface Actor {
        Map<String, String> propose(ContextAssembler.Context context);
    }

    public record Turn(ContextAssembler.Context context, long committedVersion) {}

    private final Workspace workspace;
    private final ContextAssembler assembler;
    private final ObservationRenderer renderer;

    public AgentRuntime(Workspace workspace, ContextAssembler assembler) {
        this(workspace, assembler, ObservationRenderer.full());
    }

    public AgentRuntime(Workspace workspace, ContextAssembler assembler, ObservationRenderer renderer) {
        this.renderer = Objects.requireNonNull(renderer);
        this.workspace = Objects.requireNonNull(workspace);
        this.assembler = Objects.requireNonNull(assembler);
    }

    public AgentLoop agent(AgentProfile profile, Environment environment, ToolRegistry tools, ModelClient client) {
        return new AgentLoop(new RuntimeBinding(workspace, assembler, profile, environment, tools, renderer), client);
    }

    public ContextAssembler.Context prepare(Role role, String task) {
        return assembler.assemble(workspace.view(role), role, task);
    }

    public Turn run(Role role, String task, Actor actor) {
        var context = prepare(role, task);
        workspace.checkVersion(context.version());
        var changes = Map.copyOf(actor.propose(context));
        return new Turn(context, workspace.commit(context.version(), role, changes));
    }
}
