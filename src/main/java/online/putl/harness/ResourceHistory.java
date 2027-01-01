package online.putl.harness;

import online.putl.harness.resource.Resource;
import online.putl.harness.resource.ResourceRef;

import java.util.List;
import java.util.Map;

/** Private stage bindings needed to recheck selected observations after reopening a workspace. */
public record ResourceHistory(Map<ResourceRef, String> aliases, Map<String, Exchange> exchanges) {
    public ResourceHistory {
        aliases = Map.copyOf(aliases);
        exchanges = Map.copyOf(exchanges);
    }

    public sealed interface Exchange permits Page, Read {
        List<ResourceRef> refs();
    }

    public record Read(ResourceRef ref, String source) implements Exchange {
        @Override public List<ResourceRef> refs() { return List.of(ref); }
    }

    public record PageKey(String tool, String query, String raw) {}
    public record Cursor(String token, PageKey value) {}
    public record Page(List<Resource> items, Cursor cursor, String text) implements Exchange {
        public Page { items = List.copyOf(items); }
        @Override public List<ResourceRef> refs() { return items.stream().map(Resource::ref).toList(); }
    }

    @Override public String toString() { return "ResourceHistory[exchanges=" + exchanges.size() + "]"; }
}
