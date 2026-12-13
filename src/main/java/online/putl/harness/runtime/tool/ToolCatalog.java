package online.putl.harness.runtime.tool;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.Function;

/** One availability rule for both discovery and execution against current host state. */
public final class ToolCatalog<T, S> {
    private final Map<String, T> entries;
    private final BiPredicate<T, S> available;

    public ToolCatalog(List<T> registrations, Function<T, String> name, BiPredicate<T, S> available) {
        this.available = Objects.requireNonNull(available);
        var index = new TreeMap<String, T>();
        for (T entry : registrations) {
            register(index, name.apply(Objects.requireNonNull(entry)), entry);
        }
        entries = Collections.unmodifiableMap(index);
    }

    /** Apply the same name check while a host is still collecting registrations. */
    public static <T> void register(Map<String, T> index, String key, T entry) {
        if (key.isBlank()) throw new IllegalArgumentException("Empty tool name");
        if (index.putIfAbsent(key, Objects.requireNonNull(entry)) != null) {
            throw new IllegalStateException("Duplicate tool: " + key);
        }
    }

    /** Metadata lookup for the host only. Does not authorize use. */
    public Optional<T> lookup(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(entries.get(name));
    }

    public List<T> visible(S state) {
        if (state == null) return List.of();
        return entries.values().stream().filter(tool -> available.test(tool, state)).toList();
    }

    public Optional<T> resolve(String name, S state) {
        if (state == null) return Optional.empty();
        return lookup(name).filter(tool -> available.test(tool, state));
    }
}
