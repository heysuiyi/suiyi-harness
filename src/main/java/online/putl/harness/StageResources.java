package online.putl.harness;

import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.client.ModelResources;
import online.putl.harness.resource.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static online.putl.harness.resource.ResourceAccess.Purpose.*;

/** Private resource identities and opaque aliases are scoped to one serial stage, never a session or model. */
final class StageResources {
    private final ResourceDirectory directory;
    private final Role role;
    private final List<ResourceRef> submitted;
    private final Map<String, Resource> pinned = new LinkedHashMap<>();

    StageResources(ResourceDirectory directory, Role role, List<ResourceRef> submitted) {
        this.directory = directory;
        this.role = role;
        this.submitted = submitted;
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

    /** Recheck only what survived the same budget pass that produced the model request. */
    ModelRequest select(ModelRequest request) {
        if (pinned.isEmpty()) return request;
        var targets = new ArrayList<ModelResources.Target>();
        pinned.forEach((alias, resource) -> {
            boolean includeDetail = !request.context().omitted().contains(detail(alias));
            var descriptor = resource.descriptor();
            var visible = includeDetail ? descriptor : new ResourceDescriptor(descriptor.type(), descriptor.name(), "");
            var allowed = directory.resolve(role, SEND, resource.ref()).orElseThrow(SecurityException::new).descriptor();
            if (!visible.type().equals(allowed.type()) || !visible.name().equals(allowed.name())
                    || includeDetail && !visible.description().equals(allowed.description())) {
                throw new SecurityException("Resource projection changed");
            }
            targets.add(new ModelResources.Target(alias, visible));
        });
        return new ModelRequest(request.turn(), request.context(), request.tools(), request.observations(),
                request.cancelled(), new ModelResources(targets, Map.of(), Map.of()));
    }
}
