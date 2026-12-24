package online.putl.harness.resource;

import online.putl.harness.runtime.tool.Tool;

/** Single validated dispatch. Use the service's actual result when reporting a source. */
public interface ResourceCall {
    ResourceAccess access();
    ResourceRef ref();
    Tool.Invocation invocation();
    Tool.Result observed(ResourceRef actualRef, String safeOutput);
}
