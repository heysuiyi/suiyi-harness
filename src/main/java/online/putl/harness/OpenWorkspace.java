package online.putl.harness;

import online.putl.harness.resource.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

import static online.putl.harness.resource.ResourceAccess.Purpose.DESCRIBE;

/** Never call a host factory, provider or cleanup under the lifecycle lock. */
final class OpenWorkspace implements WorkspaceHandle, UserResources {
    private final Harness harness;
    private final String id;
    private final OwnedResources owned = new OwnedResources();
    private ResourceDirectory directory;
    private int active;

    OpenWorkspace(Harness harness, String id, Object scope,
                  Map<String, Function<WorkspaceBinding, ResourceProvider>> factories) {
        if (id.isBlank()) throw new IllegalArgumentException("Empty workspace id");
        Objects.requireNonNull(scope);
        this.id = id;
        this.harness = harness;
        var providers = new LinkedHashMap<String, ResourceProvider>();
        try {
            factories.forEach((name, factory) -> {
                var binding = new Binding(name, scope);
                try {
                    providers.put(name, Objects.requireNonNull(factory.apply(binding), "Missing provider"));
                } finally {
                    binding.finish();
                }
            });
            directory = new ResourceDirectory(id, scope, providers);
        } catch (RuntimeException | Error failure) {
            var cleanup = owned.release();
            if (cleanup != null) failure.addSuppressed(cleanup);
            throw failure;
        }
    }

    private final class Binding implements WorkspaceBinding {
        private final String name;
        private Object scope;

        Binding(String name, Object scope) {
            this.name = name;
            this.scope = scope;
        }

        @Override public String workspaceId() { return id; }
        @Override public String provider() { return name; }

        @Override public synchronized <T> T scope(Class<T> type) {
            if (scope == null) throw new IllegalStateException("Binding closed");
            return type.cast(scope);
        }

        @Override public synchronized <T extends AutoCloseable> T own(T resource) {
            if (scope == null) throw new IllegalStateException("Binding closed");
            return owned.add(resource);
        }

        synchronized void finish() { scope = null; }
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

    @Override public Session openSession(Object... inputs) {
        var current = acquire();
        try {
            return harness.openSession(current, this::release, inputs);
        } catch (RuntimeException | Error failure) {
            release();
            throw failure;
        }
    }

    @Override public Optional<Resource> resolve(ResourceRef ref) {
        var current = acquire();
        try {
            return current.resolve(null, DESCRIBE, ref);
        } finally {
            release();
        }
    }

    @Override public Map<ResourceRef, Resource> resolveAll(List<ResourceRef> refs) {
        var current = acquire();
        try {
            return current.resolveAll(null, DESCRIBE, refs);
        } finally {
            release();
        }
    }

    @Override public ResourcePage discover(String provider, ResourceQuery query) {
        var current = acquire();
        try {
            return current.discover(null, provider, query);
        } finally {
            release();
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (directory == null) return;
            if (active != 0) throw new IllegalStateException("Workspace still in use");
            directory = null;
        }
        var cleanup = owned.release();
        if (cleanup != null) throw cleanup;
    }
}
