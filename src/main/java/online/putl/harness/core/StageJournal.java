package online.putl.harness.core;

import online.putl.harness.model.message.Message;
import online.putl.harness.runtime.observation.Observation;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** One stage's input and append boundary. Direct AgentLoop calls have no external store. */
public final class StageJournal {
    final List<Message> previous;
    final Set<Integer> settled;
    final PausedTurn resumed;
    final List<Observation> results;
    final Consumer<List<Message>> persist;
    PausedTurn pending;

    public StageJournal(List<Message> previous, Set<Integer> settled, PausedTurn resumed, List<Observation> results,
                        Consumer<List<Message>> persist) {
        this.previous = previous;
        this.settled = settled;
        this.resumed = resumed;
        this.results = results;
        this.persist = persist;
    }

    public PausedTurn pending() { return pending; }
}
