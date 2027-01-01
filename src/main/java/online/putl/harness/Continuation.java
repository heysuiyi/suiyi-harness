package online.putl.harness;

import online.putl.harness.core.PausedTurn;

import java.util.*;

/** Store-only record for the single outstanding preflight batch. Never use it as an access grant. */
public record Continuation(String reference, TaskRequest task, Optional<String> approvalMode, List<String> skills,
                           int stage, String role, String stageTask, ArtifactStore.Snapshot artifacts,
                           ResourceHistory resources, PausedTurn turn) {
    public Continuation {
        skills = List.copyOf(skills);
    }

    Continuation at(PausedTurn position, ResourceHistory bindings, List<String> active) {
        return new Continuation(reference, task, approvalMode, active, stage, role, stageTask, artifacts, bindings, position);
    }

    @Override public String toString() { return "Continuation[stage=" + stage + ", turn=" + turn.turn() + "]"; }
}
