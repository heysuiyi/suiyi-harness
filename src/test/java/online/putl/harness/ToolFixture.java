package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.runtime.tool.Tool;

import java.util.Map;

/** Build model calls with explicit identifiers and only public arguments. */
public final class ToolFixture {
    private ToolFixture() {}

    public static DecisionSource thenFinish(Decision first, String answer) {
        return request -> request.turn() == 1 ? first : new Decision.Finish(answer);
    }

    public static Tool.Spec spec(String name, String description) {
        return new Tool.Spec(name, description, Map.of());
    }

    public static Decision.Use useTool(String id, String name) { return useTool(id, name, Map.of()); }

    public static Decision.Use useTool(String id, String name, Map<String, String> arguments) {
        return new Decision.Use(new Tool.Call(id, name, arguments));
    }
}
