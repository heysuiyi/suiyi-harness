package online.putl.example.agents;

import online.putl.harness.agent.Agent;
import online.putl.harness.core.RunResult;

import java.util.Optional;
import java.util.function.BooleanSupplier;

@Agent
interface ApprovalAgent {
    record Material(String request, int version, String before, String after, BooleanSupplier canSend,
                    BooleanSupplier cancelled) {
        Material(String request, int version, String before, String after, BooleanSupplier canSend) {
            this(request, version, before, after, canSend, () -> false);
        }

        @Override public String toString() { return "[review material]"; }
    }
    enum Verdict { PASS, REJECT, ASK_USER }
    record Opinion(Verdict verdict, String reason) {
        boolean valid() { return verdict != null && reason != null && !reason.isBlank(); }
    }
    record ReviewOutcome(RunResult.Status status, Optional<Opinion> opinion) {}

    ReviewOutcome review(Material material);
}
