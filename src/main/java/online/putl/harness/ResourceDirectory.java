package online.putl.harness;

import online.putl.harness.resource.*;

import java.util.HashSet;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static online.putl.harness.resource.ResourceAccess.Purpose;

/** Routes both UI and agent access without exposing providers or the host scope to either caller. */
final class ResourceDirectory {
    private final String id;
    private final Object scope;
    private final Map<String, ResourceProvider> providers;

    ResourceDirectory(String id, Object scope, Map<String, ResourceProvider> providers) {
        this.id = id;
        this.scope = scope;
        this.providers = Map.copyOf(providers);
    }

    ResourceAccess access(Role actor, Purpose purpose) {
        return new ResourceAccess() {
            @Override public String workspaceId() { return id; }
            @Override public <T> T scope(Class<T> type) { return type.cast(scope); }
            @Override public Optional<Role> role() { return Optional.ofNullable(actor); }
            @Override public Purpose purpose() { return purpose; }
        };
    }

    void requireProvider(String name, boolean discovery) {
        var provider = providers.get(name);
        if (provider == null || discovery && !(provider instanceof Discoverable)) {
            throw new IllegalArgumentException("Unavailable resource provider: " + name);
        }
    }

    Optional<Resource> resolve(Role actor, Purpose purpose, ResourceRef ref) {
        if (!id.equals(ref.workspaceId())) return Optional.empty();
        var provider = providers.get(ref.id().provider());
        if (provider == null) return Optional.empty();
        var resource = provider.resolve(access(actor, purpose), ref);
        resource.ifPresent(r -> checkReference(ref, r.ref()));
        return resource;
    }

    /** Keep the authorization scope local to this request. Never trust provider iteration order. */
    Map<ResourceRef, Resource> resolveAll(Role actor, Purpose purpose, Collection<ResourceRef> refs) {
        var requested = new LinkedHashSet<>(refs);
        var groups = new LinkedHashMap<String, LinkedHashSet<ResourceRef>>();
        for (var ref : requested) {
            String name = ref.id().provider();
            if (id.equals(ref.workspaceId()) && providers.containsKey(name)) {
                groups.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(ref);
            }
        }
        var resolved = new LinkedHashMap<ResourceRef, Resource>();
        groups.forEach((name, group) -> {
            var page = providers.get(name).resolveAll(access(actor, purpose), List.copyOf(group));
            page.forEach((key, value) -> {
                if (!group.contains(key) || value == null) throw new SecurityException("Unexpected resource entry");
                checkReference(key, value.ref());
                resolved.put(key, value);
            });
        });
        var ordered = new LinkedHashMap<ResourceRef, Resource>();
        for (var ref : requested) {
            if (resolved.containsKey(ref)) ordered.put(ref, resolved.get(ref));
        }
        return Collections.unmodifiableMap(ordered);
    }

    Map<ResourceRef, Resource> requireAll(Role actor, Purpose purpose, Collection<ResourceRef> refs) {
        var result = resolveAll(actor, purpose, refs);
        if (!result.keySet().containsAll(refs)) throw new SecurityException("Required resource unavailable");
        return result;
    }

    static void checkReference(ResourceRef expected, ResourceRef actual) {
        if (!expected.workspaceId().equals(actual.workspaceId()) || !expected.id().equals(actual.id())) {
            throw new SecurityException("Unexpected resource identity");
        }
        if (!expected.selector().equals(actual.selector())
                || expected.revision().isPresent() && !expected.revision().equals(actual.revision())) {
            throw new ResourceConflictException();
        }
    }

    ResourcePage discover(Role actor, String name, ResourceQuery query) {
        requireProvider(name, true);
        var provider = (Discoverable) providers.get(name);
        var page = provider.discover(access(actor, Purpose.DISCOVER), Objects.requireNonNull(query));
        if (page.items().size() > query.limit()) throw new IllegalStateException("Oversized resource page");
        var seen = new HashSet<ResourceRef>();
        for (var item : page.items()) {
            var ref = item.ref();
            if (!id.equals(ref.workspaceId()) || !name.equals(ref.id().provider()) || !seen.add(ref)) {
                throw new IllegalStateException("Invalid resource page");
            }
        }
        return page;
    }
}
