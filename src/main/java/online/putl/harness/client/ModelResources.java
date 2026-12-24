package online.putl.harness.client;

import online.putl.harness.resource.ResourceDescriptor;

import java.util.List;
import java.util.Map;

/** A structured view of selected prompt data only. Source and cursor tokens are indexed by call id. */
public record ModelResources(List<Target> targets, Map<String, String> sources, Map<String, String> cursors) {
    public static final ModelResources EMPTY = new ModelResources(List.of(), Map.of(), Map.of());

    public record Target(String token, ResourceDescriptor descriptor) {}

    public ModelResources {
        targets = List.copyOf(targets);
        sources = Map.copyOf(sources);
        cursors = Map.copyOf(cursors);
    }
}
