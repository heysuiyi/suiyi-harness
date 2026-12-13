package online.putl.harness;

import online.putl.harness.client.ModelClient;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.Set;

/** Component tests control the budget, renderer and concurrent writes independently. */
public record LoopFixture(ArtifactStore artifacts, ContextAssembler assembler, ObservationRenderer renderer) {
    public LoopFixture(ArtifactStore artifacts, ContextAssembler assembler) {
        this(artifacts, assembler, ObservationRenderer.full());
    }

    public AgentLoop loop(Role role, Environment environment, ToolRegistry tools, ModelClient model) {
        return new AgentLoop(() -> new WorkspaceTurn(artifacts, assembler, role, environment.inspect(role),
                Set.of(), tools, renderer, span -> {}), model);
    }
}
