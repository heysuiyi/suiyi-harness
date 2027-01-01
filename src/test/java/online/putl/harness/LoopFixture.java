package online.putl.harness;

import online.putl.harness.client.DecisionSource;
import online.putl.harness.core.AgentLoop;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.tool.*;

import java.util.*;

/** Component tests control the budget, renderer and concurrent writes independently. */
public record LoopFixture(ArtifactStore artifacts, ContextAssembler assembler, ObservationRenderer renderer) {
    public static ContextAssembler blocks(int limit, ContextAssembler.Contributor... sources) {
        return new ContextAssembler(limit, block -> 1, List.of(sources));
    }

    public static ContextAssembler characters(int limit, ContextAssembler.Contributor... sources) {
        return new ContextAssembler(limit, block -> block.text().length(), List.of(sources));
    }

    public LoopFixture(ContextAssembler assembler) { this(new ArtifactStore(Map.of()), assembler); }

    public LoopFixture(ArtifactStore artifacts, ContextAssembler assembler) {
        this(artifacts, assembler, ObservationRenderer.full());
    }

    public AgentLoop loop(Role role, Tool<?> tool, DecisionSource model) {
        return loop(role, Environment.empty(), new ToolRegistry(List.of(tool)), model);
    }

    public AgentLoop loop(Role role, Environment environment, ToolRegistry tools, DecisionSource model) {
        return new AgentLoop(() -> new WorkspaceTurn(artifacts, assembler, role, environment.inspect(role),
                Set.of(), tools, renderer, span -> {}), model);
    }
}
