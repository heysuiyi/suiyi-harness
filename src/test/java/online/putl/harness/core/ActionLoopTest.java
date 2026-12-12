package online.putl.harness.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ActionLoopTest {
    record Selection(String key, int version, int start) {}

    @Test void semanticKeysStopNonAdjacentRepeatsBeforeSideEffects() {
        var selections = List.of(new Selection("a", 1, 0), new Selection("a", 1, 5),
                new Selection("a", 2, 0), new Selection("a", 1, 0));
        var calls = new AtomicInteger();
        var snapshots = new ArrayList<List<Integer>>();
        var reason = ActionLoop.<Integer, ActionLoop.Stop>run(4, turn -> {
            assertEquals(5 - turn.number(), turn.remaining());
            snapshots.add(turn.observations());
            return ActionLoop.invoke(selections.get(turn.number() - 1), calls::incrementAndGet);
        }, (stop, history) -> {
            assertEquals(List.of(1, 2, 3), history);
            return stop;
        });
        assertEquals(ActionLoop.Stop.REPEATED_ACTION, reason);
        assertEquals(3, calls.get());
        assertEquals(List.of(), snapshots.get(0));
        assertThrows(UnsupportedOperationException.class, () -> snapshots.get(2).add(8));
    }

    @Test void finalActionCountsTowardsBudgetAndMayProduceTypedEvidence() {
        var output = ActionLoop.<Integer, Integer>run(1, turn -> ActionLoop.invoke("measure", () -> 13),
                (stop, history) -> {
                    assertEquals(ActionLoop.Stop.TURN_LIMIT, stop);
                    return history.get(0);
                });
        assertEquals(13, output);
        assertEquals("done", ActionLoop.<Integer, String>run(1, turn -> ActionLoop.finish("done"),
                (stop, history) -> fail()));
    }

    @Test void preservesHostErrorsAndDoesNotReplayFailedOperations() {
        var failure = new IllegalArgumentException("invalid range");
        assertSame(failure, assertThrows(IllegalArgumentException.class, () ->
                ActionLoop.run(4, turn -> ActionLoop.invoke("item", () -> { throw failure; }),
                        (stop, history) -> fail())));
        assertThrows(IllegalArgumentException.class, () -> ActionLoop.run(0, turn -> fail(), (s, h) -> fail()));
    }
}
