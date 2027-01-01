package online.putl.harness.approval;

import online.putl.harness.runtime.tool.Tool;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Immutable host configuration. Review material and handing a command to the host are separate opt-ins. */
public final class ReviewSpec<T> {
    private final RiskLevel risk;
    private final boolean handoff;
    private final BiFunction<Tool.Invocation, T, ?> projection;

    private ReviewSpec(RiskLevel risk, boolean handoff, BiFunction<Tool.Invocation, T, ?> projection) {
        this.risk = Objects.requireNonNull(risk);
        this.handoff = handoff;
        this.projection = projection;
    }

    /** Risk alone applies to any tool, without disclosing a private command. */
    public static ReviewSpec<Object> of(RiskLevel risk) {
        return new ReviewSpec<>(risk, false, null);
    }

    /** Permit the trusted host to receive the original immutable command in a pending batch. */
    public ReviewSpec<T> allowInputHandoff() {
        return handoff ? this : new ReviewSpec<>(risk, true, projection);
    }

    /** Only this projection is visible to the reviewer. The tool supplies the command type. */
    public <C extends T> ReviewSpec<C> material(Function<? super C, ?> project) {
        Objects.requireNonNull(project);
        return new ReviewSpec<>(risk, handoff,
                (call, input) -> input == null ? null : Objects.requireNonNull(project.apply(input)));
    }

    /** Project the validated arguments and pinned target, including calls proposed by a ModelClient. */
    public ReviewSpec<T> callMaterial(Function<Tool.Invocation, ?> project) {
        Objects.requireNonNull(project);
        return new ReviewSpec<>(risk, handoff, (call, input) -> Objects.requireNonNull(project.apply(call)));
    }

    public RiskLevel risk() { return risk; }
    public boolean canDefer(Object input) { return input == null || handoff; }

    public ApprovalItem item(int index, ApprovalTool tool, Tool.Invocation call, T input) {
        return new ApprovalItem(index, tool, projection == null ? null : projection.apply(call, input));
    }
}
