package online.putl.harness;

import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.ModelResources;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.function.Consumer;

import static online.putl.harness.resource.ResourceAccess.Purpose.*;

/** Private resource identities and opaque aliases are scoped to one serial stage, never a session or model. */
final class StageResources {
    private final ResourceDirectory directory;
    private final Role role;
    private final List<ResourceRef> submitted;
    private final Map<String, Resource> pinned = new LinkedHashMap<>();
    private final Consumer<ResourceEvent> events;
    private final Map<String, Page> pages = new HashMap<>();
    private final Map<String, Read> reads = new HashMap<>();
    private final Map<String, ResourceRef> visible = new HashMap<>();
    private final Map<String, Cursor> cursors = new HashMap<>();
    private final Map<String, Citation> sources = new HashMap<>();

    private record Cursor(String token, String tool, String query, String raw) {}
    private record Page(Map<String, Resource> items, Cursor cursor, String text) {}
    private record Read(ResourceRef ref, String source) {}

    StageResources(ResourceDirectory directory, Role role, List<ResourceRef> submitted, Consumer<ResourceEvent> events) {
        this.directory = directory;
        this.role = role;
        this.submitted = submitted;
        this.events = events;
    }

    private static String token(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    /** Resolve inside the first turn so revocation and conflicts are ordinary run outcomes. */
    private void pin() {
        if (directory == null) throw new SecurityException("No resource scope");
        var unique = new LinkedHashMap<ResourceRef, Resource>();
        for (var ref : submitted) {
            var resource = directory.resolve(role, DESCRIBE, ref).orElseThrow(SecurityException::new);
            unique.putIfAbsent(resource.ref(), resource);
        }
        unique.values().forEach(resource -> pinned.put(token("r"), resource));
    }

    List<Block> inputs() {
        if (submitted.isEmpty()) return List.of();
        if (pinned.isEmpty()) pin();
        var blocks = new ArrayList<Block>();
        pinned.forEach((alias, resource) -> {
            var descriptor = resource.descriptor();
            blocks.add(Block.data("@resource/" + alias, describe(alias, descriptor), 0, true));
            if (!descriptor.description().isEmpty()) {
                blocks.add(Block.data(detail(alias), "ref=" + alias + " " + descriptor.description(), 0, false));
            }
        });
        return blocks;
    }

    private static String describe(String alias, ResourceDescriptor descriptor) {
        return "ref=" + alias + " type=" + descriptor.type() + " name=" + descriptor.name();
    }

    private static String detail(String alias) { return "@resource-detail/" + alias; }

    boolean canUse(String provider, Tool.Call call) {
        var ref = visible.get(call.arguments().get("ref"));
        return ref != null && ref.id().provider().equals(provider) && directory.resolve(role, USE, ref).isPresent();
    }

    ResourceAdapters.Call call(Tool.Invocation invocation) {
        var ref = visible.get(invocation.call().arguments().get("ref"));
        return new ResourceAdapters.Call(directory.access(role, USE), ref, invocation);
    }

    void record(ResourceAdapters.Call call, Tool.Result result) {
        var actual = call.source(result);
        reads.put(call.invocation().call().id(), actual == null
                ? new Read(call.ref(), null) : new Read(actual, token("e")));
    }

    boolean acceptsCursor(Tool.Call call) {
        String key = call.arguments().get("cursor");
        if (key.isEmpty()) return true;
        var cursor = cursors.get(key);
        return cursor != null && call.name().equals(cursor.tool()) && call.arguments().get("text").equals(cursor.query());
    }

    Tool.Result discover(String provider, Tool.Call call, int pageSize) {
        var cursor = Optional.ofNullable(cursors.get(call.arguments().get("cursor"))).map(Cursor::raw);
        var query = new ResourceQuery(call.arguments().get("text"), pageSize, cursor);
        var page = directory.discover(role, provider, query);
        var results = new LinkedHashMap<String, Resource>();
        var text = new StringJoiner("\n");
        for (var item : page.items()) {
            var ref = item.ref();
            if (ref.revision().isEmpty()) {
                ref = directory.resolve(role, DESCRIBE, ref).orElseThrow(SecurityException::new).ref();
            }
            String alias = token("r");
            results.put(alias, new Resource(ref, item.descriptor()));
            text.add(describe(alias, item.descriptor()) + " " + item.descriptor().description());
        }
        var next = page.nextCursor().map(raw -> new Cursor(token("p"), call.name(), query.text(), raw)).orElse(null);
        if (next != null) text.add("cursor=" + next.token());
        var projected = new Page(results, next, text.toString());
        pages.put(call.id(), projected);
        return Tool.Result.next(new Observation.Output(projected.text()));
    }

    void observed(Observation result) {
        if (result.status() != Observation.Status.SUCCESS) return;
        String id = result.call().id();
        var page = pages.get(id);
        if (page != null) {
            events.accept(new ResourceEvent(ResourceEvent.Kind.DISCOVERED, id,
                    page.items().values().stream().map(Resource::ref).toList()));
        }
        var read = reads.get(id);
        if (read != null && read.source() != null) {
            events.accept(new ResourceEvent(ResourceEvent.Kind.OBSERVED, id, List.of(read.ref())));
        }
    }

    /** Project the source in the same block as its output. Raw execution history stays deterministic. */
    List<Observation> project(List<Observation> history) {
        if (reads.isEmpty()) return history;
        return history.stream().map(raw -> {
            var read = reads.get(raw.call().id());
            if (read == null || read.source() == null || raw.status() != Observation.Status.SUCCESS) return raw;
            return new Observation(raw.turn(), raw.version(), raw.call(), raw.status(),
                    "source=" + read.source() + "\n" + raw.text(), raw.evidence());
        }).toList();
    }

    private ModelResources.Target target(String alias, Resource resource, boolean includeDetail) {
        var descriptor = resource.descriptor();
        var allowed = directory.resolve(role, SEND, resource.ref()).orElseThrow(SecurityException::new).descriptor();
        if (!descriptor.type().equals(allowed.type()) || !descriptor.name().equals(allowed.name())
                || includeDetail && !descriptor.description().equals(allowed.description())) {
            throw new SecurityException("Resource projection changed");
        }
        visible.put(alias, resource.ref());
        return new ModelResources.Target(alias, includeDetail ? descriptor
                : new ResourceDescriptor(descriptor.type(), descriptor.name(), ""));
    }

    Optional<Citation> citation(String sourceId) {
        var citation = sources.get(sourceId);
        if (citation == null) return Optional.empty();
        directory.resolve(role, CITE, citation.ref()).orElseThrow(SecurityException::new);
        return Optional.of(citation);
    }

    /** Rebuild the live grant set from exactly the blocks selected by this budget pass. */
    ModelRequest select(ModelRequest request) {
        if (pinned.isEmpty() && pages.isEmpty() && reads.isEmpty()) return request;
        visible.clear();
        sources.clear();
        cursors.clear();
        var targets = new ArrayList<ModelResources.Target>();
        var selectedSources = new LinkedHashMap<String, String>();
        var selectedCursors = new LinkedHashMap<String, String>();
        pinned.forEach((alias, resource) -> targets.add(target(alias, resource,
                !request.context().omitted().contains(detail(alias)))));
        for (var observation : request.observations()) {
            if (observation.status() != Observation.Status.SUCCESS) continue;
            var id = observation.call().id();
            var page = pages.get(id);
            if (page != null && page.text().equals(observation.text())) {
                page.items().forEach((alias, resource) -> targets.add(target(alias, resource, true)));
                if (page.cursor() != null) {
                    cursors.put(page.cursor().token(), page.cursor());
                    selectedCursors.put(id, page.cursor().token());
                }
            }
            var read = reads.get(id);
            if (read == null) continue;
            directory.resolve(role, SEND, read.ref()).orElseThrow(SecurityException::new);
            if (read.source() != null) {
                sources.put(read.source(), new Citation(read.ref(), observation.call().name()));
                selectedSources.put(id, read.source());
            }
        }
        return new ModelRequest(request.turn(), request.context(), request.tools(), request.observations(),
                request.cancelled(), new ModelResources(targets, selectedSources, selectedCursors));
    }
}
