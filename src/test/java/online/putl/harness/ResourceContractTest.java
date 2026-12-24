package online.putl.harness;

import online.putl.harness.resource.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ResourceContractTest {
    private final ResourceRef a = new ResourceRef("work", new ResourceId("first", "42"));
    private final ResourceRef b = new ResourceRef("work", new ResourceId("second", "42"));
    private final ResourceRef part = new ResourceRef("work", a.id(), Optional.of("v7"),
            Optional.of(new Selector("part", "3")));

    @Test
    void fullReferencesDeduplicateWithoutMergingSeparateProvidersRevisionsOrSelections() {
        var refs = new ArrayList<>(List.of(a, b, part, a));
        var request = new TaskRequest("check", refs, WorkspaceFocus.EMPTY);
        refs.clear();
        assertEquals(List.of(a, b, part), request.targets());
        assertThrows(UnsupportedOperationException.class, request.references()::clear);
        assertNotEquals(part, new ResourceRef("elsewhere", part.id(), part.revision(), part.selector()));
        assertNotEquals(part, new ResourceRef("work", part.id(), Optional.of("v8"), part.selector()));
        assertNotEquals(part, new ResourceRef("work", part.id(), part.revision(), Optional.empty()));
    }

    @Test
    void snapshotsFocusInPriorityOrderWithoutOpeningBackgroundObjects() {
        var selection = new ArrayList<>(List.of(part));
        var focus = new WorkspaceFocus(Optional.of(b), selection, List.of(a, b));
        selection.clear();
        assertEquals(List.of(a), new TaskRequest("check", List.of(a), focus).targets());
        assertEquals(List.of(part), new TaskRequest("check", List.of(), focus).targets());
        var current = new WorkspaceFocus(Optional.of(b), List.of(), List.of(a));
        assertEquals(List.of(b), new TaskRequest("check", List.of(), current).targets());
        var background = new WorkspaceFocus(Optional.empty(), List.of(), List.of(a));
        assertTrue(new TaskRequest("check", List.of(), background).targets().isEmpty());
        assertTrue(new TaskRequest("check").targets().isEmpty());
    }

    @Test
    void rejectsMalformedIdentitiesPagesAndTasksAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new ResourceId(" ", "key"));
        assertThrows(IllegalArgumentException.class, () -> new ResourceRef("", a.id()));
        assertThrows(IllegalArgumentException.class, () -> new Selector("part", ""));
        assertThrows(IllegalArgumentException.class, () -> new ResourceQuery("", 0));
        assertThrows(IllegalArgumentException.class, () -> new ResourceQuery("", ResourceQuery.MAX_LIMIT + 1));
        assertThrows(IllegalArgumentException.class, () -> new TaskRequest(" "));
        var items = new ArrayList<Resource>();
        var page = new ResourcePage(items, Optional.empty());
        items.add(new Resource(a, new ResourceDescriptor("type", "A", "")));
        assertTrue(page.items().isEmpty());
    }
}
