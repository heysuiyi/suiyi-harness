package online.putl.example.workspace;

import online.putl.example.workspace.ConcurrentEdits.*;
import online.putl.harness.resource.ResourceConflictException;
import online.putl.harness.resource.ResourceRef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(12)
class ConcurrentEditsTest {
    @Test void differentFieldsOfTheSameDocumentConflict() throws Exception {
        var results = ConcurrentEdits.race();
        assertEquals(Set.of(COMPLETED, CONFLICT), Set.of(results.get(0).status(), results.get(1).status()));
        assertEquals(1, results.stream().filter(r -> r.value(Receipt.class).isPresent()).count());
    }

    @Test void onlyDeclaredDependenciesAreCheckedAndNoUnversionedOverwriteIsAllowed() {
        var store = new Store();
        var initial = store.propose("body", "new");
        var background = store.background();
        store.changeBackground();
        assertNotEquals(background, store.background());
        assertEquals(2, store.commit("editor", initial).version());
        var next = store.propose("title", "other");
        var ref = next.target();
        var missing = new ResourceRef(ref.workspaceId(), ref.id(), Optional.empty(), ref.selector());
        assertThrows(ResourceConflictException.class, () -> store.commit("editor",
                new Edit(next.key(), next.actor(), missing, next.ruleVersion(), next.text())));
        store.changeRules();
        assertThrows(ResourceConflictException.class, () -> store.commit("editor", next));
        assertEquals(3, store.commit("editor", store.propose("title", "valid")).version());
    }

    @Test void concurrentConfirmationAndLostResponseReturnOneReceiptForOneCommand() throws Exception {
        var store = new Store();
        var edit = store.propose("body", "first");
        assertTrue(store.receipt("editor", edit.key()).isEmpty());
        var different = new Edit(edit.key(), edit.actor(), edit.target(), edit.ruleVersion(), "changed");
        assertThrows(SecurityException.class, () -> store.commit("editor", different));
        var gate = new CyclicBarrier(2);
        Callable<Receipt> confirm = () -> {
            gate.await(4, TimeUnit.SECONDS);
            return store.commit("editor", edit);
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(confirm);
            var second = pool.submit(confirm);
            first.get(); // The first client lost its response.
            var recovered = store.receipt("editor", edit.key()).orElseThrow();
            var receipt = second.get();
            assertEquals(receipt, recovered);
            assertTrue(store.receipt("another", edit.key()).isEmpty());
            assertEquals(2, receipt.version());
            store.changeRules();
            assertEquals(receipt, store.commit("editor", edit));
            assertThrows(SecurityException.class, () -> store.commit("another", edit));
            assertThrows(SecurityException.class, () -> store.commit("editor", different));
            assertEquals(3, store.commit("editor", store.propose("title", "next")).version());
            assertEquals(receipt, store.receipt("editor", edit.key()).orElseThrow());
        } finally {
            pool.shutdownNow();
        }
    }
}
