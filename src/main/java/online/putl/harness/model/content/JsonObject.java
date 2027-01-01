package online.putl.harness.model.content;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;

/** Immutable JSON data. Gateways handle parsing and serialization. */
public final class JsonObject {
    private static final int MAX_DEPTH = 128;
    private static final JsonObject EMPTY = new JsonObject(Map.of());
    private final Map<String, Object> values;

    public JsonObject(Map<String, ?> values) {
        this.values = snapshot(Objects.requireNonNull(values), Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    public static JsonObject of(Map<String, ?> values) { return new JsonObject(values); }
    public static JsonObject empty() { return EMPTY; }

    /** Nested objects and arrays are read-only maps and lists. JSON null is preserved. */
    public Map<String, Object> values() { return values; }
    public Object get(String name) { return values.get(name); }

    private static void enter(Object container, Set<Object> path) {
        if (path.size() >= MAX_DEPTH) throw new IllegalArgumentException("JSON nesting exceeds " + MAX_DEPTH);
        if (!path.add(container)) throw new IllegalArgumentException("Cyclic JSON data");
    }

    private static Map<String, Object> snapshot(Map<?, ?> source, Set<Object> path) {
        enter(source, path);
        var result = new LinkedHashMap<String, Object>();
        source.forEach((key, value) -> {
            if (!(key instanceof String name)) throw new IllegalArgumentException("Expected a JSON string key");
            if (result.containsKey(name)) throw new IllegalArgumentException("Duplicate JSON key");
            result.put(name, snapshot(value, path));
        });
        path.remove(source);
        return Collections.unmodifiableMap(result);
    }

    private static Object snapshot(Object value, Set<Object> path) {
        if (value == null || value instanceof String || value instanceof Boolean
                || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                || value.getClass() == BigInteger.class || value.getClass() == BigDecimal.class
                || value instanceof Double d && Double.isFinite(d)
                || value instanceof Float f && Float.isFinite(f)) return value;
        if (value instanceof JsonObject object) return snapshot(object.values, path);
        if (value instanceof Map<?, ?> map) return snapshot(map, path);
        if (value instanceof List<?> list) {
            enter(list, path);
            var result = new ArrayList<>(list.size());
            for (var item : list) result.add(snapshot(item, path));
            path.remove(list);
            return Collections.unmodifiableList(result);
        }
        throw new IllegalArgumentException("Expected a JSON value with finite numbers");
    }

    @Override public boolean equals(Object other) {
        return other instanceof JsonObject object && values.equals(object.values);
    }

    @Override public int hashCode() { return values.hashCode(); }
    @Override public String toString() { return "JsonObject[size=" + values.size() + "]"; }
}
