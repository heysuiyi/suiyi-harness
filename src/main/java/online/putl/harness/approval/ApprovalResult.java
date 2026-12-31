package online.putl.harness.approval;

import java.util.*;

/** Only the request can issue a complete, position-checked result. */
public final class ApprovalResult {
    /** A pending channel is a host-approved route. Omit it for personal confirmation. */
    public record Answer(int index, ApprovalDecision decision, Optional<String> channel) {
        public Answer(int index, ApprovalDecision decision) { this(index, decision, Optional.empty()); }
        public Answer {
            Objects.requireNonNull(decision);
            Objects.requireNonNull(channel);
            if (index < 0 || channel.isPresent() && (decision != ApprovalDecision.PENDING || channel.get().isBlank())) {
                throw new IllegalArgumentException("Invalid review answer");
            }
        }

        @Override public String toString() { return index + " " + decision; }
    }

    private final Object token;
    private final List<Answer> answers;

    ApprovalResult(Object token, List<Answer> answers) {
        this.token = token;
        this.answers = List.copyOf(answers);
    }

    List<Answer> verify(Object expected) {
        if (token != expected) throw new IllegalArgumentException("Unexpected approval result");
        return answers;
    }
}
