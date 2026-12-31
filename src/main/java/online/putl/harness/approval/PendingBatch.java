package online.putl.harness.approval;

import online.putl.harness.resource.ResourceRef;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;

/** Host-only snapshot. Persist concrete commands under the verified scope before returning a receipt. */
public record PendingBatch(List<Item> items) {
    public PendingBatch { items = List.copyOf(items); }

    /** Excluded positions disclose only their index and safe outcome. */
    public record Item(ApprovalResult.Answer answer, Optional<Command> command, Optional<Observation.Status> status) {
        public Item {
            boolean excluded = answer.decision() == ApprovalDecision.DENY;
            if (excluded == command.isPresent() || excluded != status.isPresent()
                    || status.orElse(null) == Observation.Status.SUCCESS) {
                throw new IllegalArgumentException("Invalid pending item");
            }
        }

        public int index() { return answer.index(); }
        public ApprovalDecision decision() { return answer.decision(); }
        public Optional<String> channel() { return answer.channel(); }
    }

    /** Stable host target, resolved resource (if any) and explicitly authorized immutable input. */
    public static final class Command {
        private final Tool.Call call;
        private final Optional<String> target;
        private final Optional<ResourceRef> resource;
        private final Object input;

        public Command(Tool.Call call, Optional<String> target, Optional<ResourceRef> resource, Object input) {
            this.call = Objects.requireNonNull(call);
            this.target = Objects.requireNonNull(target);
            this.resource = Objects.requireNonNull(resource);
            this.input = input;
        }

        public Tool.Call call() { return call; }
        public Optional<String> target() { return target; }
        public Optional<ResourceRef> resource() { return resource; }
        public <T> Optional<T> input(Class<T> type) {
            return Optional.ofNullable(input).filter(type::isInstance).map(type::cast);
        }
    }

    @Override public String toString() { return "PendingBatch[items=" + items.size() + "]"; }
}
