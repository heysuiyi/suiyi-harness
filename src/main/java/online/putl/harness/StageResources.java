package online.putl.harness;

import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.ResourceHistory.*;
import online.putl.harness.client.*;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static online.putl.harness.resource.ResourceAccess.Purpose.*;

/** Private resource identities and opaque aliases are scoped to one serial stage, never a session or model. */
final class StageResources {
    private final ResourceDirectory directory;
    private final Role role;
    private final List<ResourceRef> submitted;
    private List<ResourceRef> inherited = List.of();
    private final Map<String, Resource> pinned = new LinkedHashMap<>();
    private List<Block> inputs;
    // Stable names keep repeated queries deterministic. Only the per-request maps below grant access.
    private final Map<ResourceRef, String> aliases = new HashMap<>();
    private final Map<PageKey, Cursor> continuations = new HashMap<>();
    private final Consumer<ResourceEvent> events;
    private final Map<String, Exchange> exchanges = new HashMap<>();
    private final Map<String, Observation> annotated = new HashMap<>();
    private final Map<String, ResourceRef> visible = new HashMap<>();
    private final Map<String, PageKey> cursors = new HashMap<>();
    private final Map<String, Citation> sources = new HashMap<>();

    ResourceHistory snapshot() { return new ResourceHistory(aliases, exchanges); }

    void restore(ResourceHistory saved) {
        // Live visible references, send permissions and citations are rebuilt by select().
        aliases.putAll(saved.aliases());
        exchanges.putAll(saved.exchanges());
        for (var exchange : exchanges.values()) {
            if (exchange instanceof Page page && page.cursor() != null) {
                continuations.put(page.cursor().value(), page.cursor());
            }
        }
    }

    void deferred(Tool.Call call, ResourceRef ref) {
        // A later receipt is subject to SEND, but cannot grant a new source citation.
        exchanges.put(call.id(), new Read(ref, null));
    }

    StageResources(ResourceDirectory directory, Role role, List<ResourceRef> submitted, Consumer<ResourceEvent> events) {
        this.directory = directory;
        this.role = role;
        this.submitted = submitted;
        this.events = events;
    }

    boolean scoped() { return directory != null; }
    String roleId() { return role.id(); }
    String workspaceId() { return directory.id(); }
    boolean explicitTarget() { return !submitted.isEmpty(); }
    List<ResourceRef> pinnedTargets() { return pinned.values().stream().map(Resource::ref).distinct().toList(); }
    List<ResourceRef> observedSubjects() { return sources.values().stream().map(Citation::ref).distinct().toList(); }
    Optional<ResourceRef> subject(String token) { return Optional.ofNullable(sources.get(token)).map(Citation::ref); }

    void inherit(List<ResourceRef> focus) {
        if (!explicitTarget()) inherited = List.copyOf(focus);
    }

    boolean permitsHistory(List<ResourceRef> refs) {
        var current = explicitTarget() ? submitted : inherited;
        for (var ref : refs) {
            if (current.stream().noneMatch(target -> target.id().equals(ref.id())
                    && target.workspaceId().equals(ref.workspaceId()) && target.selector().equals(ref.selector())
                    && (target.revision().isEmpty() || target.revision().equals(ref.revision())))) return false;
            try {
                if (directory.resolve(role, SEND, ref).isEmpty()) return false;
            } catch (ResourceConflictException | SecurityException stale) {
                return false;
            }
        }
        return true;
    }

    private static String token(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    private String alias(ResourceRef ref) { return aliases.computeIfAbsent(ref, ignored -> token("r")); }

    /** Pin once inside the first turn. SEND permission is still checked for every request. */
    List<Block> inputs() {
        var targets = explicitTarget() ? submitted : inherited;
        if (targets.isEmpty()) return List.of();
        if (inputs != null) return inputs;
        if (directory == null) throw new SecurityException("No resource scope");
        var blocks = new ArrayList<Block>();
        for (var resource : directory.requireAll(role, DESCRIBE, targets).values()) {
            String alias = alias(resource.ref());
            if (pinned.putIfAbsent(alias, resource) != null) continue;
            var descriptor = resource.descriptor();
            blocks.add(Block.data("@resource/" + alias, describe(alias, descriptor), 0, true));
            if (!descriptor.description().isEmpty()) {
                blocks.add(Block.data(detail(alias), "ref=" + alias + " " + descriptor.description(), 0, false));
            }
        }
        inputs = List.copyOf(blocks);
        return inputs;
    }

    private static String describe(String alias, ResourceDescriptor descriptor) {
        return "ref=" + alias + " type=" + descriptor.type() + " name=" + descriptor.name();
    }

    private static String detail(String alias) { return "@resource-detail/" + alias; }

    boolean canUse(String provider, Tool.Call call) {
        var ref = visible.get(call.jsonArguments().get("ref"));
        return ref != null && ref.id().provider().equals(provider) && directory.resolve(role, USE, ref).isPresent();
    }

    ResourceAdapters.Call call(Tool.Invocation invocation) {
        var ref = visible.get(invocation.call().jsonArguments().get("ref"));
        return new ResourceAdapters.Call(directory.access(role, USE), ref, invocation);
    }

    void record(ResourceAdapters.Call call, Tool.Result result) {
        if (result.status() != Observation.Status.SUCCESS) return;
        var actual = call.source(result);
        exchanges.put(call.invocation().call().id(), actual == null
                ? new Read(call.ref(), null) : new Read(actual, token("e")));
    }

    boolean acceptsCursor(Tool.Call call) {
        String key = call.arguments().get("cursor");
        if (key.isEmpty()) return true;
        var cursor = cursors.get(key);
        return cursor != null && call.name().equals(cursor.tool())
                && call.arguments().get("text").equals(cursor.query());
    }

    Supplier<ResourcePage> discovery(String provider, Tool.Call call, int pageSize) {
        var cursor = Optional.ofNullable(cursors.get(call.arguments().get("cursor"))).map(PageKey::raw);
        var query = new ResourceQuery(call.arguments().get("text"), pageSize, cursor);
        return () -> fetch(provider, query);
    }

    private ResourcePage fetch(String provider, ResourceQuery query) {
        var page = directory.discover(role, provider, query);
        var unresolved = page.items().stream().map(Resource::ref).filter(r -> r.revision().isEmpty()).toList();
        if (unresolved.isEmpty()) return page;
        var results = new LinkedHashMap<ResourceRef, Resource>();
        var descriptions = directory.requireAll(role, DESCRIBE, unresolved);
        for (var item : page.items()) {
            var ref = descriptions.getOrDefault(item.ref(), item).ref();
            if (results.putIfAbsent(ref, new Resource(ref, item.descriptor())) != null) {
                throw new IllegalStateException("Duplicate resolved candidate");
            }
        }
        return new ResourcePage(List.copyOf(results.values()), page.nextCursor());
    }

    Observation publish(Observation observation, ResourcePage page) {
        var call = observation.call();
        var text = new StringJoiner("\n");
        for (var item : page.items()) {
            text.add(describe(alias(item.ref()), item.descriptor()) + " " + item.descriptor().description());
        }
        var next = page.nextCursor().map(raw -> continuations.computeIfAbsent(
                new PageKey(call.name(), call.arguments().get("text"), raw), key -> new Cursor(token("p"), key))).orElse(null);
        if (next != null) text.add("cursor=" + next.token());
        var body = text.toString();
        exchanges.put(call.id(), new Page(page.items(), next, body));
        return new Observation(observation.turn(), observation.version(), call, observation.status(), body);
    }

    void observed(Observation result) {
        if (result.status() != Observation.Status.SUCCESS) return;
        String id = result.call().id();
        var exchange = exchanges.get(id);
        if (exchange == null || exchange instanceof Read read && read.source() == null) return;
        var kind = exchange instanceof Page ? ResourceEvent.Kind.DISCOVERED : ResourceEvent.Kind.OBSERVED;
        events.accept(new ResourceEvent(kind, id, exchange.refs()));
    }

    /** Called after rendering only for intact exchanges, before the budget pass. */
    Observation annotate(Observation raw) {
        var id = raw.call().id();
        if (!(exchanges.get(id) instanceof Read read) || read.source() == null
                || raw.status() != Observation.Status.SUCCESS) return raw;
        return annotated.computeIfAbsent(id, ignored -> new Observation(raw.turn(), raw.version(), raw.call(),
                raw.status(), "source=" + read.source() + "\n" + raw.text(), raw.evidence()));
    }

    private Map<ResourceRef, Resource> authorizeSend(TurnRequest request) {
        var refs = new LinkedHashSet<ResourceRef>();
        pinned.values().forEach(resource -> refs.add(resource.ref()));
        for (var observation : request.observations()) {
            var exchange = exchanges.get(observation.call().id());
            if (exchange != null && observation.status() == Observation.Status.SUCCESS) refs.addAll(exchange.refs());
        }
        return directory.requireAll(role, SEND, refs);
    }

    private ModelResources.Target target(String alias, Resource resource, boolean includeDetail,
                                         Map<ResourceRef, Resource> authorized) {
        var descriptor = resource.descriptor();
        var allowed = authorized.get(resource.ref()).descriptor();
        if (!descriptor.type().equals(allowed.type()) || !descriptor.name().equals(allowed.name())
                || includeDetail && !descriptor.description().isEmpty()
                && !descriptor.description().equals(allowed.description())) {
            throw new SecurityException("Resource projection changed");
        }
        return new ModelResources.Target(alias, includeDetail ? descriptor
                : new ResourceDescriptor(descriptor.type(), descriptor.name(), ""));
    }

    Optional<Decision.Finish> resolveCitations(Decision.Finish finish) {
        var resolved = finish.resolveCitations(id -> Optional.ofNullable(sources.get(id)));
        if (resolved.isPresent() && !resolved.get().citations().isEmpty()) {
            directory.requireAll(role, CITE, resolved.get().citations().stream().map(Citation::ref).toList());
        }
        return resolved;
    }

    Optional<Citation> citation(String sourceId) {
        var citation = sources.get(sourceId);
        if (citation == null) return Optional.empty();
        directory.resolve(role, CITE, citation.ref()).orElseThrow(SecurityException::new);
        return Optional.of(citation);
    }

    /** Rebuild the live grant set from exactly the blocks selected by this budget pass. */
    TurnRequest select(TurnRequest request) {
        if (pinned.isEmpty() && exchanges.isEmpty()) return request;
        if (directory == null) throw new SecurityException("No resource scope");
        visible.clear();
        sources.clear();
        cursors.clear();
        var authorized = authorizeSend(request);
        var targets = new LinkedHashMap<String, ModelResources.Target>();
        var selectedSources = new LinkedHashMap<String, String>();
        var selectedCursors = new LinkedHashMap<String, String>();
        var omitted = request.context().omitted();
        Collection<String> hidden = pinned.size() > 1 ? Set.copyOf(omitted) : omitted;
        pinned.forEach((alias, resource) -> {
            targets.put(alias, target(alias, resource, !hidden.contains(detail(alias)), authorized));
            visible.put(alias, resource.ref());
        });
        for (var observation : request.observations()) {
            if (observation.status() != Observation.Status.SUCCESS) continue;
            var id = observation.call().id();
            var exchange = exchanges.get(id);
            if (exchange instanceof Page page) {
                boolean intact = page.text().equals(observation.text());
                for (var resource : page.items()) {
                    var alias = aliases.get(resource.ref());
                    var projected = target(alias, resource, true, authorized);
                    if (intact) {
                        targets.put(alias, projected);
                        visible.put(alias, resource.ref());
                    }
                }
                if (intact && page.cursor() != null) {
                    cursors.put(page.cursor().token(), page.cursor().value());
                    selectedCursors.put(id, page.cursor().token());
                }
            } else if (exchange instanceof Read read && annotated.get(id) == observation) {
                // Only the exact annotation selected by TurnInputs carries provenance.
                sources.put(read.source(), new Citation(read.ref(), observation.call().name()));
                selectedSources.put(id, read.source());
            }
        }
        return new TurnRequest(request.turn(), request.context(), request.tools(), request.observations(),
                request.cancelled(), new ModelResources(List.copyOf(targets.values()), selectedSources, selectedCursors));
    }
}
