package online.putl.harness;

import online.putl.harness.client.ModelRequest;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Session-local host facilities. Only the projected view crosses the model boundary. */
public final class WorkspaceContext {
    private enum Phase { REGISTERING, INITIALIZING, READY, FAILED, CLOSED }

    private List<Object> inputs;
    private final Map<Class<?>, Object> bindings = new HashMap<>();
    private final List<Workspace.Resource> resources = new ArrayList<>();
    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final List<Consumer<WorkspaceView>> views = new ArrayList<>();
    private final List<ContextAssembler.Contributor> data = new ArrayList<>();
    private final Map<Role, ReadHistory> histories = new HashMap<>();
    private final Map<Class<?>, List<BiConsumer<Role, Object>>> listeners = new HashMap<>();
    private final ArrayDeque<AutoCloseable> owned = new ArrayDeque<>();
    private Phase phase = Phase.REGISTERING;
    private Communication channel;
    private ToolRegistry registry;
    private ContextAssembler assembler;
    private Predicate<Tool.Invocation> permitted = invocation -> true;
    private Predicate<ModelRequest> send = request -> true;

    WorkspaceContext(List<Object> inputs, Map<String, Tool> declared) {
        this.inputs = inputs;
        tools.putAll(declared);
    }

    public <T> T input(Class<T> type) {
        if (inputs.size() != 1) throw new IllegalArgumentException("Expected one workspace input");
        return input(0, type);
    }

    public <T> T input(int index, Class<T> type) {
        return type.cast(inputs.get(index));
    }

    public <T> void resource(Class<T> type, T value) {
        require(Phase.REGISTERING);
        if (bindings.putIfAbsent(type, type.cast(Objects.requireNonNull(value))) != null) {
            throw new IllegalStateException("Duplicate capability: " + type.getName());
        }
    }

    public void resource(String name, Consumer<WorkspaceContext> initialize, Class<?>... requires) {
        resource(new Workspace.Resource(name, initialize, requires));
    }

    public void resource(Workspace.Resource resource) {
        require(Phase.REGISTERING);
        resources.add(Objects.requireNonNull(resource));
    }

    public <T> T get(Class<T> type) {
        Object value = bindings.get(type);
        if (value == null) throw new IllegalStateException("Missing capability: " + type.getName());
        return type.cast(value);
    }

    public void tool(Tool tool) {
        configuring();
        ToolRegistry.register(tools, tool);
    }

    public void communication(Communication channel) {
        configuring();
        if (this.channel != null) throw new IllegalStateException("Duplicate communication channel");
        this.channel = Objects.requireNonNull(channel);
    }

    public Communication communication() {
        return channel == null ? Communication.NONE : channel;
    }

    /** Repeated before and after approval. Keep this check free of prompts and side effects. */
    public void guard(Predicate<Tool.Invocation> check) {
        configuring();
        permitted = permitted.and(check);
    }

    /** Authorize the complete selected input, including any earlier tool output. */
    public void authorizingRequests(Predicate<ModelRequest> check) {
        configuring();
        send = send.and(check);
    }

    /** Sample current facts, trusted rules and tool restrictions together. Must be repeatable. */
    public void contribute(Consumer<WorkspaceView> source) {
        configuring();
        views.add(Objects.requireNonNull(source));
    }

    /** Optional material selected by the context budget. Cannot supply instructions. */
    public void data(ContextAssembler.Contributor source) {
        configuring();
        data.add(Objects.requireNonNull(source));
    }

    public ReadHistory reads(Role actor) {
        require(Phase.READY);
        return histories.computeIfAbsent(actor, ignored -> new ReadHistory());
    }

    public <E> void on(Class<E> event, BiConsumer<Role, E> receiver) {
        configuring();
        Objects.requireNonNull(receiver);
        listeners.computeIfAbsent(event, ignored -> new ArrayList<>())
                .add((actor, value) -> receiver.accept(actor, event.cast(value)));
    }

    public void publish(Role actor, Object event) {
        require(Phase.READY);
        try {
            for (var listener : listeners.getOrDefault(event.getClass(), List.of())) listener.accept(actor, event);
        } catch (RuntimeException failure) {
            // A required rule may be missing. Never reuse partially updated resources.
            phase = Phase.FAILED;
            throw failure;
        }
    }

    /** Only explicitly owned resources are closed, in reverse order, also on a failed open. */
    public <T extends AutoCloseable> T own(T resource) {
        configuring();
        owned.push(resource);
        return resource;
    }

    void initialize(int budget) {
        require(Phase.REGISTERING);
        for (var resource : resources) {
            for (var type : resource.requires()) {
                if (!bindings.containsKey(type)) {
                    throw new IllegalStateException(resource.name() + " requires " + type.getName());
                }
            }
        }
        phase = Phase.INITIALIZING;
        resources.forEach(resource -> resource.initialize().accept(this));
        resources.clear();
        registry = new ToolRegistry(List.copyOf(tools.values()));
        assembler = new ContextAssembler(budget, block -> block.text().length(), data);
        tools.clear();
        data.clear();
        phase = Phase.READY;
    }

    private WorkspaceView view(Role role, String task) {
        require(Phase.READY);
        var view = new WorkspaceView(role, task, registry.names());
        views.forEach(source -> source.accept(view));
        return view;
    }

    WorkspaceTurn turn(Role role, String task, ArtifactStore artifacts) {
        var presented = view(role, task);
        var tools = registry.forTurn(presented.targets(), invocation -> view(role, task)
                .permits(invocation.call().name(), invocation.target().orElse(null)) && permitted.test(invocation));
        return new WorkspaceTurn(artifacts, assembler, role, presented.environment(), presented.disabled(),
                tools, ObservationRenderer.full(), span -> record(role, span));
    }

    private void record(Role role, TextEvidence span) {
        reads(role).record(span);
        publish(role, span);
    }

    Set<String> toolNames() { return registry.names(); }
    boolean canSend(ModelRequest request) { return send.test(request); }

    void close() {
        phase = Phase.CLOSED;
        listeners.clear();
        histories.values().forEach(ReadHistory::clear);
        histories.clear();
        IllegalStateException error = null;
        while (!owned.isEmpty()) {
            try {
                owned.pop().close();
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                if (error == null) error = new IllegalStateException("Workspace cleanup failed", failure);
                else error.addSuppressed(failure);
            }
        }
        bindings.clear();
        inputs = List.of();
        permitted = invocation -> false;
        send = request -> false;
        tools.clear();
        resources.clear();
        views.clear();
        data.clear();
        channel = null;
        registry = null;
        assembler = null;
        if (error != null) throw error;
    }

    private void configuring() {
        if (phase != Phase.REGISTERING && phase != Phase.INITIALIZING) {
            throw new IllegalStateException("Workspace registration closed");
        }
    }

    private void require(Phase expected) {
        if (phase != expected) throw new IllegalStateException("Unexpected workspace phase: " + phase);
    }
}
