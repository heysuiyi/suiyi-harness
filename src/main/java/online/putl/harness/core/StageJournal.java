package online.putl.harness.core;

import online.putl.harness.model.message.Message;
import online.putl.harness.runtime.observation.Observation;

import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

/** One stage's input and append boundary. Direct AgentLoop calls have no external store. */
public final class StageJournal {
    final List<Message> previous;
    final Set<Integer> settled;
    final PausedTurn resumed;
    final List<Observation> results;
    final BiConsumer<List<Message>, PausedTurn> persist;
    PausedTurn pending;

    public StageJournal(List<Message> previous, Set<Integer> settled, PausedTurn resumed,
                        BiConsumer<List<Message>, PausedTurn> persist) {
        this.previous = previous;
        this.settled = settled;
        this.resumed = resumed;
        this.results = resumed == null ? List.of() : resumed.lastBatch();
        this.persist = persist;
    }

    public PausedTurn pending() { return pending; }
}
