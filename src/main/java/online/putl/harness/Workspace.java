package online.putl.harness;

import online.putl.harness.agent.Skill;
import online.putl.harness.approval.ReviewSpec;
import online.putl.harness.module.WorkspaceModule;
import online.putl.harness.resource.ResourceProvider;
import online.putl.harness.resource.WorkspaceBinding;
import online.putl.harness.runtime.tool.*;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

/** Reusable declarations. A fresh context is supplied for every open, before the first task. */
@FunctionalInterface
public interface Workspace {
    void prepare(WorkspaceContext context);

    /** Tools known without opening the workspace. Register scope-dependent tools in prepare. */
    default List<Tool<?>> tools() { return List.of(); }

    /** Static declarations only. Dynamic tools carry their specification at registration. */
    default Map<String, ReviewSpec<?>> reviewSpecs() { return Map.of(); }

    /** Trusted definitions in installation order. Installing a skill does not activate it. */
    default List<Skill> skills() { return List.of(); }

    default Map<String, Function<WorkspaceBinding, ResourceProvider>> providers() { return Map.of(); }

    static Builder builder() { return new Builder(); }

    /** Opt in to model-selected skills. The loader and its catalog are local to each session. */
    static WorkspaceModule skillLoader() {
        return w -> w.resource("load_skill", ctx -> ctx.get(SessionSkills.class).installLoader(ctx),
                SessionSkills.class);
    }

    /** Reusable declaration. Allocate mutable resource state inside the initializer on each open. */
    record Resource(String name, Consumer<WorkspaceContext> initialize, List<Class<?>> requires) {
        public Resource {
            if (name.isBlank()) throw new IllegalArgumentException("Empty resource name");
            Objects.requireNonNull(initialize);
            requires = List.copyOf(requires);
        }

        public Resource(String name, Consumer<WorkspaceContext> initialize, Class<?>... requires) {
            this(name, initialize, List.of(requires));
        }
    }

    final class Builder {
        private final Map<String, Tool<?>> tools = new LinkedHashMap<>();
        private final Map<String, ReviewSpec<?>> reviews = new HashMap<>();
        private final Map<String, Skill> skills = new LinkedHashMap<>();
        private final Map<String, Function<WorkspaceBinding, ResourceProvider>> providers = new LinkedHashMap<>();
        private final List<Consumer<WorkspaceContext>> declarations = new ArrayList<>();
        private final Set<WorkspaceModule> installing = Collections.newSetFromMap(new IdentityHashMap<>());

        /**
         * Expand declarations in place. Only recursion on the current path is rejected.
         * A failed installation may have added declarations. Discard the builder in that case.
         */
        public Builder install(WorkspaceModule module) {
            Objects.requireNonNull(module, "module");
            if (!installing.add(module)) throw new IllegalStateException("Circular workspace module installation");
            try {
                module.configure(this);
                return this;
            } finally {
                installing.remove(module);
            }
        }

        private <T> Builder register(Map<String, T> entries, String kind, String name, T value) {
            if (entries.putIfAbsent(name, Objects.requireNonNull(value)) != null) {
                throw new IllegalStateException("Duplicate " + kind + ": " + name);
            }
            return this;
        }

        /** One instance per open handle. Resource and tool components below still initialize per session. */
        public Builder provider(String name, Function<WorkspaceBinding, ResourceProvider> factory) {
            if (name.isBlank()) throw new IllegalArgumentException("Empty provider name");
            return register(providers, "provider", name, factory);
        }

        public Builder skill(Skill skill) { return register(skills, "skill", skill.name(), skill); }
        public Builder tool(Tool<?> tool) { ToolRegistry.register(tools, tool); return this; }
        public Builder tool(Tool<?> tool, ExecutionMode mode) { return tool(tool.withMode(mode)); }

        public <T> Builder tool(Tool<T> tool, ExecutionMode mode, ReviewSpec<? super T> review) {
            Objects.requireNonNull(review);
            tool(tool, mode);
            reviews.put(tool.spec().name(), review);
            return this;
        }

        private Builder declare(Consumer<WorkspaceContext> step) {
            declarations.add(step);
            return this;
        }

        /** Bind a capability per open. Shared services can be returned directly by the factory. */
        public <T> Builder resource(Class<T> type, Function<WorkspaceContext, ? extends T> factory) {
            Objects.requireNonNull(type);
            Objects.requireNonNull(factory);
            return declare(context -> context.resource(type, factory.apply(context)));
        }

        /** Initialize only after every required capability has been registered and checked. */
        public Builder resource(String name, Consumer<WorkspaceContext> initialize, Class<?>... requires) {
            return resource(new Resource(name, initialize, requires));
        }

        public Builder resource(Resource resource) {
            Objects.requireNonNull(resource);
            return declare(context -> context.resource(resource));
        }

        public Builder communication(Function<WorkspaceContext, Communication> factory) {
            Objects.requireNonNull(factory);
            return declare(context -> context.communication(factory.apply(context)));
        }

        public Workspace build() {
            var registered = List.copyOf(tools.values());
            var specs = Map.copyOf(reviews);
            var catalog = List.copyOf(skills.values());
            var factories = Collections.unmodifiableMap(new LinkedHashMap<>(providers));
            var steps = List.copyOf(declarations);
            return new Workspace() {
                @Override public List<Tool<?>> tools() { return registered; }
                @Override public Map<String, ReviewSpec<?>> reviewSpecs() { return specs; }
                @Override public List<Skill> skills() { return catalog; }
                @Override public Map<String, Function<WorkspaceBinding, ResourceProvider>> providers() {
                    return factories;
                }
                @Override public void prepare(WorkspaceContext context) { steps.forEach(step -> step.accept(context)); }
            };
        }
    }
}
