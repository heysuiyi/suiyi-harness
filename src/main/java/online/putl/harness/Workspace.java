package online.putl.harness;

import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/** Reusable declarations. A fresh context is supplied for every open, before the first task. */
@FunctionalInterface
public interface Workspace {
    void prepare(WorkspaceContext context);

    /** Tools known without opening the workspace. Register scope-dependent tools in prepare. */
    default List<Tool> tools() { return List.of(); }

    static Builder builder() { return new Builder(); }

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
        private final Map<String, Tool> tools = new LinkedHashMap<>();
        private final List<Consumer<WorkspaceContext>> declarations = new ArrayList<>();

        public Builder tool(Tool tool) {
            ToolRegistry.register(tools, tool);
            return this;
        }

        /** Bind a capability per open. Shared services can be returned directly by the factory. */
        public <T> Builder resource(Class<T> type, Function<WorkspaceContext, ? extends T> factory) {
            Objects.requireNonNull(type);
            Objects.requireNonNull(factory);
            declarations.add(context -> context.resource(type, factory.apply(context)));
            return this;
        }

        /** Initialize only after every required capability has been registered and checked. */
        public Builder resource(String name, Consumer<WorkspaceContext> initialize, Class<?>... requires) {
            return resource(new Resource(name, initialize, requires));
        }

        public Builder resource(Resource resource) {
            Objects.requireNonNull(resource);
            declarations.add(context -> context.resource(resource));
            return this;
        }

        public Builder communication(Function<WorkspaceContext, Communication> factory) {
            Objects.requireNonNull(factory);
            declarations.add(context -> context.communication(factory.apply(context)));
            return this;
        }

        public Workspace build() {
            var registered = List.copyOf(tools.values());
            var steps = List.copyOf(declarations);
            return new Workspace() {
                @Override public List<Tool> tools() { return registered; }
                @Override public void prepare(WorkspaceContext context) {
                    steps.forEach(step -> step.accept(context));
                }
            };
        }
    }
}
