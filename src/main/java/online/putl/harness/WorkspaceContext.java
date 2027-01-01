package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.resource.ResourceRef;
import online.putl.harness.resource.ResourceTools;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.*;

import java.util.*;
import java.util.function.*;

/** Conversation-local host facilities. Only the projected view crosses the model boundary. */
public final class WorkspaceContext {
    private enum Phase { REGISTERING, INITIALIZING, READY, FAILED, CLOSED }

    private List<Object> inputs;
    private final Map<Class<?>, Object> bindings = new HashMap<>();
    private final List<Workspace.Resource> resources = new ArrayList<>();
    private final Map<String, Tool<?>> tools = new LinkedHashMap<>();
    private final Map<String, ReviewSpec<?>> reviews = new HashMap<>();
    private final List<Consumer<WorkspaceView>> views = new ArrayList<>();
    private final List<ContextAssembler.Contributor> data = new ArrayList<>();
    private final Map<Role, ReadHistory> histories = new HashMap<>();
    private final Map<Class<?>, List<BiConsumer<Role, Object>>> listeners = new HashMap<>();
    private final OwnedResources owned = new OwnedResources();
    private ResourceDirectory directory;
    private Phase phase = Phase.REGISTERING;
    private Communication channel;
    private ContextAssembler assembler;
    private ToolRegistry registry;
    private Predicate<Tool.Invocation> permitted = invocation -> true;
    private Predicate<TurnRequest> send = request -> true;

    WorkspaceContext(List<Object> inputs, Map<String, Tool<?>> declared, Map<String, ReviewSpec<?>> specs,
                     ResourceDirectory directory) {
        this.directory = directory;
        this.inputs = inputs;
        tools.putAll(declared);
        reviews.putAll(specs);
    }

    public <T> T input(Class<T> type) {
        if (inputs.size() != 1) throw new IllegalArgumentException("Expected one workspace input");
        return input(0, type);
    }

    public <T> T input(int index, Class<T> type) { return type.cast(inputs.get(index)); }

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

    public void tool(Tool<?> tool, ExecutionMode mode) { tool(tool.withMode(mode)); }

    public <T> void tool(Tool<T> tool, ExecutionMode mode, ReviewSpec<? super T> review) {
        Objects.requireNonNull(review);
        tool(tool, mode);
        reviews.put(tool.spec().name(), review);
    }

    public void tool(Tool<?> tool) {
        configuring();
        ToolRegistry.register(tools, tool);
    }

    public ResourceTools resourceTools() {
        configuring();
        if (directory == null) throw new IllegalStateException("Resource tools require openWorkspace");
        return new ResourceAdapters(directory);
    }

    public void communication(Communication channel) {
        configuring();
        if (this.channel != null) throw new IllegalStateException("Duplicate communication channel");
        this.channel = Objects.requireNonNull(channel);
    }

    public Communication communication() { return channel == null ? Communication.NONE : channel; }

    /** Repeated before and after approval. Keep this check free of prompts and side effects. */
    public void guard(Predicate<Tool.Invocation> check) {
        configuring();
        permitted = permitted.and(check);
    }

    /** Authorize the complete selected input, including any earlier tool output. */
    public void authorizingRequests(Predicate<TurnRequest> check) {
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
        return owned.add(resource);
    }

    void initialize(int budget, ApprovalRegistry approvals) {
        require(Phase.REGISTERING);
        for (var resource : resources) {
            for (var type : resource.requires()) {
                if (bindings.containsKey(type)) continue;
                throw new IllegalStateException(resource.name() + " requires " + type.getName());
            }
        }
        phase = Phase.INITIALIZING;
        resources.forEach(resource -> resource.initialize().accept(this));
        approvals.validate(tools.keySet(), reviews);
        resources.clear();
        assembler = new ContextAssembler(budget, block -> block.text().length(), data);
        data.clear();
        registry = new ToolRegistry(List.copyOf(tools.values()));
        phase = Phase.READY;
    }

    private WorkspaceView view(Role role, String task) {
        require(Phase.READY);
        var view = new WorkspaceView(role, task, tools.keySet());
        views.forEach(source -> source.accept(view));
        return view;
    }

    Optional<String> workspaceId() { return Optional.ofNullable(directory).map(ResourceDirectory::id); }

    StageResources resources(Role role, List<ResourceRef> targets) {
        return new StageResources(directory, role, targets, event -> publish(role, event));
    }

    Supplier<WorkspaceTurn> stage(Role role, String task, ArtifactStore artifacts, StageResources stage,
                                  Approval approval) {
        var review = approval == null ? null : new ToolReview(approval, reviews, communication());
        return () -> {
            var presented = view(role, task);
            var current = registry.forTurn(presented.targets(), invocation -> {
                var call = invocation.call();
                return view(role, task).permits(call.name(), invocation.target().orElse(null))
                        && permitted.test(invocation) && ResourceAdapters.permits(tools.get(call.name()), stage, call);
            });
            return new WorkspaceTurn(artifacts, assembler, role, presented.environment(), presented.disabled(),
                    current, ObservationRenderer.full(), span -> record(role, span), stage, review);
        };
    }

    private void record(Role role, TextEvidence span) {
        reads(role).record(span);
        publish(role, span);
    }

    Set<String> toolNames() { return Set.copyOf(tools.keySet()); }
    boolean canSend(TurnRequest request) { return send.test(request); }

    void close() {
        phase = Phase.CLOSED;
        listeners.clear();
        histories.values().forEach(ReadHistory::clear);
        histories.clear();
        try {
            owned.close();
        } finally {
            directory = null;
            bindings.clear();
            inputs = List.of();
            permitted = invocation -> false;
            send = request -> false;
            tools.clear();
            reviews.clear();
            resources.clear();
            views.clear();
            data.clear();
            channel = null;
            assembler = null;
            registry = null;
        }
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
