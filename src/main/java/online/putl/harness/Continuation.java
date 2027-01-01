package online.putl.harness;

import online.putl.harness.core.PausedTurn;

import java.util.*;

/** Store-only record for the single outstanding preflight batch. Never use it as an access grant. */
public record Continuation(String reference, TaskRequest task, Optional<String> approvalMode, List<String> skills,
                           int stage, String role, String stageTask, ArtifactStore.Snapshot artifacts,
                           ResourceHistory resources, PausedTurn turn, int messageStart) {
    public Continuation {
        skills = List.copyOf(skills);
        if (messageStart < 0) throw new IllegalArgumentException("Invalid stage message position");
    }

    public Continuation(String reference, TaskRequest task, Optional<String> approvalMode, List<String> skills,
                        int stage, String role, String stageTask, ArtifactStore.Snapshot artifacts,
                        ResourceHistory resources, PausedTurn turn) {
        this(reference, task, approvalMode, skills, stage, role, stageTask, artifacts, resources, turn, 0);
    }

    Continuation startingAt(int first) {
        return new Continuation(reference, task, approvalMode, skills, stage, role, stageTask, artifacts, resources, turn,
                first);
    }

    Continuation at(PausedTurn position, ResourceHistory bindings, List<String> active) {
        return new Continuation(reference, task, approvalMode, active, stage, role, stageTask, artifacts, bindings, position,
                messageStart);
    }

    @Override public String toString() { return "Continuation[stage=" + stage + ", turn=" + turn.turn() + "]"; }
}
