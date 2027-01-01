package online.putl.harness;

import online.putl.harness.resource.*;

import java.util.*;
import java.util.function.Function;

import static online.putl.harness.resource.ResourceAccess.Purpose.DESCRIBE;

/** Never call a host factory, provider or cleanup under the lifecycle lock. */
final class OpenWorkspace implements WorkspaceHandle, UserResources {
    @FunctionalInterface
    interface ConversationFactory {
        Conversation create(ResourceDirectory resources, Runnable release, ConversationStore store, Object[] inputs);
    }

    private final ConversationFactory conversations;
    private final String id;
    private final OwnedResources owned = new OwnedResources();
    private ResourceDirectory directory;
    private int active;

    OpenWorkspace(ConversationFactory conversations, String id, Object scope,
                  Map<String, Function<WorkspaceBinding, ResourceProvider>> factories) {
        if (id.isBlank()) throw new IllegalArgumentException("Empty workspace id");
        Objects.requireNonNull(scope);
        this.id = id;
        this.conversations = conversations;
        directory = OwnedResources.open(() -> {
            var providers = new LinkedHashMap<String, ResourceProvider>();
            factories.forEach((name, factory) -> {
                try (var binding = new Binding(name, scope)) {
                    providers.put(name, Objects.requireNonNull(factory.apply(binding), "Missing provider"));
                }
            });
            return new ResourceDirectory(id, scope, providers);
        }, owned::close);
    }

    private final class Binding implements WorkspaceBinding, AutoCloseable {
        private final String name;
        private Object scope;

        Binding(String name, Object scope) {
            this.name = name;
            this.scope = scope;
        }

        @Override public String workspaceId() { return id; }
        @Override public String provider() { return name; }

        private void requireActive() {
            if (scope == null) throw new IllegalStateException("Binding closed");
        }

        @Override public synchronized <T> T scope(Class<T> type) {
            requireActive();
            return type.cast(scope);
        }

        @Override public synchronized <T extends AutoCloseable> T own(T resource) {
            requireActive();
            return owned.add(resource);
        }

        @Override public synchronized void close() { scope = null; }
    }

    @Override public String workspaceId() { return id; }

    @Override public synchronized UserResources resources() {
        requireOpen();
        return this;
    }

    private void requireOpen() {
        if (directory == null) throw new IllegalStateException("Workspace is closed");
    }

    private synchronized ResourceDirectory acquire() {
        requireOpen();
        active++;
        return directory;
    }

    private synchronized void release() { active--; }

    @Override public Conversation conversation(ConversationStore store, Object... inputs) {
        var current = acquire();
        return OwnedResources.open(() -> conversations.create(current, this::release, store, inputs), this::release);
    }

    private <T> T use(Function<ResourceDirectory, T> operation) {
        var current = acquire();
        try {
            return operation.apply(current);
        } finally {
            release();
        }
    }

    @Override public Optional<Resource> resolve(ResourceRef ref) {
        return use(d -> d.resolve(null, DESCRIBE, ref));
    }

    @Override public Map<ResourceRef, Resource> resolveAll(List<ResourceRef> refs) {
        return use(d -> d.resolveAll(null, DESCRIBE, refs));
    }

    @Override public ResourcePage discover(String provider, ResourceQuery query) {
        return use(d -> d.discover(null, provider, query));
    }

    @Override public void close() {
        synchronized (this) {
            if (directory == null) return;
            if (active != 0) throw new IllegalStateException("Workspace still in use");
            directory = null;
        }
        owned.close();
    }
}
