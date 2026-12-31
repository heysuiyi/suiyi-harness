package online.putl.harness.resource;

import online.putl.harness.runtime.tool.Tool;

import java.util.function.Function;
import java.util.function.Predicate;

/** Adapters return ordinary tools. Register them through WorkspaceContext.tool. */
public interface ResourceTools {
    default Tool<Void> discoveryTool(String toolName, String provider) {
        return discoveryTool(toolName, provider, 20);
    }

    Tool<Void> discoveryTool(String toolName, String provider, int pageSize);

    Tool<Void> on(String provider, Tool.Spec spec, Predicate<ResourceCall> authorize,
                  Function<ResourceCall, Tool.Result> execute);
}
