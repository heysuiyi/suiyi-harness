package online.putl.harness;

import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Immutable declarations become ordinary tools bound to a single stage before dispatch. */
final class ResourceAdapters implements ResourceTools {
    private final ResourceDirectory directory;

    ResourceAdapters(ResourceDirectory directory) {
        this.directory = directory;
    }

    private interface Adapter extends Tool.Handler {
        boolean permits(StageResources stage, Tool.Call call);
        Tool bind(Binding binding, Tool.Spec spec);

        @Override default String execute(Tool.Invocation invocation) {
            throw new IllegalStateException("A resource tool requires a workspace stage");
        }
    }

    /** Per-dispatch capture. The owner binds inputs, a worker fills the result, the owner publishes it. */
    static final class Binding {
        private final StageResources stage;
        private Supplier<ResourcePage> query;
        private ResourcePage page;
        private Call operation;
        private Tool.Result returned;

        Binding(StageResources stage) { this.stage = stage; }

        Tool bind(Tool tool) {
            return tool.handler() instanceof Adapter adapter ? adapter.bind(this, tool.spec()) : tool;
        }

        Observation merge(Observation raw) {
            if (raw.status() != Observation.Status.SUCCESS) return raw;
            if (page != null) return stage.publish(raw, page);
            if (operation != null) stage.record(operation, returned);
            return raw;
        }
    }

    static boolean permits(Tool tool, StageResources stage, Tool.Call call) {
        return !(tool.handler() instanceof Adapter adapter) || adapter.permits(stage, call);
    }

    @Override public Tool discoveryTool(String toolName, String provider, int pageSize) {
        directory.requireProvider(provider, true);
        if (pageSize < 1 || pageSize > ResourceQuery.MAX_LIMIT) throw new IllegalArgumentException("Invalid page size");
        var spec = new Tool.Spec(toolName, "Find accessible resources. Use a returned ref for subsequent operations.",
                Map.of("text", "Search query", "cursor", "Empty for first page, otherwise the previous cursor token"));
        return new Tool(spec, i -> false, new Search(provider, pageSize));
    }

    @Override public Tool on(String provider, Tool.Spec spec, Predicate<ResourceCall> authorize,
                             Function<ResourceCall, Tool.Result> execute) {
        directory.requireProvider(provider, false);
        if (!spec.parameters().containsKey("ref")) throw new IllegalArgumentException("Missing ref parameter");
        return new Tool(spec, i -> false, new Operation(provider, Objects.requireNonNull(authorize),
                Objects.requireNonNull(execute)));
    }

    private record Search(String provider, int pageSize) implements Adapter {
        @Override public boolean permits(StageResources stage, Tool.Call call) {
            return stage.acceptsCursor(call);
        }

        @Override public Tool bind(Binding binding, Tool.Spec spec) {
            return Tool.responding(spec, i -> {
                binding.query = binding.stage.discovery(provider, i.call(), pageSize);
                return true;
            }, (invocation, progress) -> {
                binding.page = binding.query.get();
                return Tool.Result.next(new Observation.Output(""));
            });
        }
    }

    private record Operation(String provider, Predicate<ResourceCall> authorize,
                             Function<ResourceCall, Tool.Result> handler) implements Adapter {
        @Override public boolean permits(StageResources stage, Tool.Call call) {
            return stage.canUse(provider, call);
        }

        @Override public Tool bind(Binding binding, Tool.Spec spec) {
            return Tool.responding(spec, i -> {
                if (!authorize.test(binding.stage.call(i))) return false;
                binding.operation = binding.stage.call(i);
                return true;
            }, (invocation, progress) -> {
                binding.returned = Objects.requireNonNull(handler.apply(binding.operation));
                return binding.returned;
            });
        }
    }

    /** An observed result must actually be returned by this dispatch. Dropped or replayed values carry no source. */
    static final class Call implements ResourceCall {
        private final ResourceAccess access;
        private final ResourceRef ref;
        private final Tool.Invocation invocation;
        private Tool.Result observed;
        private ResourceRef actual;

        Call(ResourceAccess access, ResourceRef ref, Tool.Invocation invocation) {
            this.access = access;
            this.ref = ref;
            this.invocation = invocation;
        }

        @Override public ResourceAccess access() { return access; }
        @Override public ResourceRef ref() { return ref; }
        @Override public Tool.Invocation invocation() { return invocation; }

        @Override public Tool.Result observed(ResourceRef actualRef, String safeOutput) {
            if (observed != null || safeOutput.isBlank()) throw new IllegalArgumentException("Invalid observation");
            ResourceDirectory.checkReference(ref, actualRef);
            actual = actualRef;
            observed = Tool.Result.next(new Observation.Output(safeOutput));
            return observed;
        }

        ResourceRef source(Tool.Result result) { return observed == result ? actual : null; }
    }
}
