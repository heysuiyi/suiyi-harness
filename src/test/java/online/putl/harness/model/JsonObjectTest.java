package online.putl.harness.model;

import online.putl.harness.model.content.JsonObject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JsonObjectTest {
    @Test void boundsNestingAcrossArraysMapsAndExistingSnapshots() {
        Object branch = JsonObject.empty();
        for (int i = 0; i < 63; i++) branch = List.of(Map.of("nested", branch));
        var atLimit = JsonObject.of(Map.of("tree", branch));
        assertThrows(IllegalArgumentException.class, () -> JsonObject.of(Map.of("nested", atLimit)));
        assertThrows(IllegalArgumentException.class, () -> JsonObject.of(Map.of("items", List.of(atLimit.values()))));
    }

    @Test void snapshotsNestedObjectsAndArraysIncludingNulls() {
        var item = new HashMap<String, Object>();
        item.put("quantity", 2);
        item.put("discount", null);
        var items = new ArrayList<>(Arrays.asList(item, null, JsonObject.of(Map.of("gift", true))));
        var source = new LinkedHashMap<String, Object>();
        source.put("items", items);
        source.put("note", null);
        var value = new JsonObject(source);
        item.clear();
        items.clear();
        source.clear();

        assertEquals(List.of("items", "note"), List.copyOf(value.values().keySet()));
        assertNull(value.get("note"));
        var array = (List<?>) value.get("items");
        var first = (Map<?, ?>) array.get(0);
        assertEquals(2, first.get("quantity"));
        assertTrue(first.containsKey("discount"));
        assertNull(first.get("discount"));
        assertNull(array.get(1));
        assertEquals(Map.of("gift", true), array.get(2));
        assertThrows(UnsupportedOperationException.class, first::clear);
        assertThrows(UnsupportedOperationException.class, array::clear);
        assertThrows(UnsupportedOperationException.class, value.values()::clear);
    }

    @Test void preservesNumberTypesAndPrecision() {
        var numbers = List.of((byte) 1, (short) 2, 3, 4L, 5.5f, 6.5d,
                new BigInteger("9223372036854775808"), new BigDecimal("0.123456789012345678901"));
        assertEquals(numbers, JsonObject.of(Map.of("numbers", numbers)).get("numbers"));
    }

    @Test void rejectsCyclesButAcceptsSharedChildren() {
        var child = new HashMap<String, Object>();
        var array = new ArrayList<>();
        array.add(child);
        array.add(child);
        var value = JsonObject.of(Map.of("items", array));
        child.put("cycle", array);
        assertThrows(IllegalArgumentException.class, () -> JsonObject.of(child));
        array.clear();
        array.add(array);
        assertThrows(IllegalArgumentException.class, () -> JsonObject.of(Map.of("items", array)));
        assertEquals(List.of(Map.of(), Map.of()), value.get("items"));
        assertEquals(JsonObject.empty(), JsonObject.of(Map.of()));
        assertEquals(value.hashCode(), JsonObject.of(value.values()).hashCode());
    }

    @Test void rejectsNonJsonValuesAtAnyDepth() {
        for (var invalid : List.of(Double.NaN, Float.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
                new AtomicInteger(42), new Object(), Set.of("value"), Map.of(1, "value"))) {
            assertThrows(IllegalArgumentException.class, () -> JsonObject.of(Map.of("items", List.of(invalid))));
        }
        var invalidKey = new HashMap<String, Object>();
        invalidKey.put(null, "value");
        assertThrows(IllegalArgumentException.class, () -> JsonObject.of(invalidKey));
    }

    @Test void validatesToolMetadataAndKeepsPayloadsOutOfDiagnostics() {
        var schema = Map.of("type", "object", "properties", Map.of("privateKey", Map.of("default", "secret")));
        var parameters = JsonObject.of(schema);
        var tool = ToolDefinition.of("lookup", "private description", schema);
        assertEquals(new ToolDefinition("lookup", "private description", parameters), tool);
        assertFalse(tool.toString().contains("private"));
        assertFalse(tool.toString().contains("secret"));
        assertFalse(parameters.toString().contains("privateKey"));
        assertFalse(parameters.toString().contains("secret"));
        assertThrows(IllegalArgumentException.class, () -> new ToolDefinition(" ", "lookup", parameters));
        assertThrows(IllegalArgumentException.class, () -> new ToolDefinition("lookup", "", parameters));
        assertThrows(NullPointerException.class, () -> new ToolDefinition("lookup", "lookup", null));
    }
}
