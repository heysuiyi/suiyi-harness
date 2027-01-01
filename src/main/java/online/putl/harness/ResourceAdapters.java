package online.putl.harness;

import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.*;

/** Immutable declarations become ordinary tools bound to a single stage before dispatch. */
record ResourceAdapters(ResourceDirectory directory) implements ResourceTools {
    private record Adapter(BiPredicate<StageResources, Tool.Call> permits,
                           BiPredicate<Binding, Tool.Invocation> authorize,
                           Function<Binding, Tool.Result> execute) implements Tool.Handler {
        @Override public String execute(Tool.Invocation invocation) {
            throw new IllegalStateException("A resource tool requires a workspace stage");
        }
    }

    /** One dispatch. Only the owner touches the stage, including when publishing worker results. */
    static final class Binding {
        private final StageResources stage;
        private Supplier<ResourcePage> query;
        private ResourcePage page;
        private Tool.Invocation selected;
        private ResourceRef pinned;
        private Call operation;
        private Tool.Result returned;

        Binding(StageResources stage) { this.stage = stage; }

        Tool<?> bind(Tool<?> tool) {
            if (!(tool.handler() instanceof Adapter adapter)) return tool;
            return Tool.of(tool.spec(), i -> adapter.authorize.test(this, i),
                    (i, progress) -> adapter.execute.apply(this));
        }

        boolean canDefer() { return query == null; }
        Optional<ResourceRef> resource() { return Optional.ofNullable(pinned); }

        /** After the live USE check, bind a fresh call on the owner thread, never a reviewer-provided target. */
        void ready() {
            if (selected == null) return;
            operation = stage.call(selected);
            if (!pinned.equals(operation.ref())) throw new ResourceConflictException();
        }

        Observation merge(Observation raw) {
            if (raw.status() != Observation.Status.SUCCESS) return raw;
            if (page != null) return stage.publish(raw, page);
            if (operation != null) stage.record(operation, returned);
            return raw;
        }
    }

    static boolean permits(Tool<?> tool, StageResources stage, Tool.Call call) {
        return !(tool.handler() instanceof Adapter adapter) || adapter.permits.test(stage, call);
    }

    @Override public Tool<Void> discoveryTool(String toolName, String provider, int pageSize) {
        directory.requireProvider(provider, true);
        if (pageSize < 1 || pageSize > ResourceQuery.MAX_LIMIT) throw new IllegalArgumentException("Invalid page size");
        var spec = new Tool.Spec(toolName, "Find accessible resources. Use a returned ref for subsequent operations.",
                Map.of("text", "Search query", "cursor", "Empty for first page, otherwise the previous cursor token"));
        return Tool.of(spec, i -> false, new Adapter(StageResources::acceptsCursor, (binding, i) -> {
            binding.query = binding.stage.discovery(provider, i.call(), pageSize);
            return true;
        }, binding -> {
            binding.page = binding.query.get();
            return Tool.Result.next(new Observation.Output(""));
        }));
    }

    @Override public Tool<Void> on(String provider, Tool.Spec spec, Predicate<ResourceCall> authorize,
                                   Function<ResourceCall, Tool.Result> execute) {
        directory.requireProvider(provider, false);
        if (!(spec.parameters().get("properties") instanceof Map<?, ?> fields) || !fields.containsKey("ref")) {
            throw new IllegalArgumentException("Missing ref parameter");
        }
        Objects.requireNonNull(authorize);
        Objects.requireNonNull(execute);
        return Tool.of(spec, i -> false, new Adapter((stage, call) -> stage.canUse(provider, call), (binding, i) -> {
            var candidate = binding.stage.call(i);
            if (!authorize.test(candidate)) return false;
            binding.selected = i;
            binding.pinned = candidate.ref();
            return true;
        }, binding -> {
            binding.returned = Objects.requireNonNull(execute.apply(binding.operation));
            return binding.returned;
        }));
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
