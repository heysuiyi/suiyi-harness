package online.putl.harness.approval;

import java.util.Objects;
import java.util.function.Function;

/** Host-only registration. Supply immutable commands and project only data authorized for the reviewer. */
public final class ReviewSpec {
    private final RiskLevel risk;
    private final Class<?> type;
    private final Function<Object, ?> projection;

    private ReviewSpec(RiskLevel risk, Class<?> type, Function<Object, ?> projection) {
        this.risk = Objects.requireNonNull(risk);
        this.type = type;
        this.projection = projection;
    }

    /** No private input is disclosed to the reviewer or eligible for handoff. */
    public static ReviewSpec of(RiskLevel risk) { return new ReviewSpec(risk, null, null); }

    /** Opt in to handing the original typed command to the trusted host, separately from its projection. */
    public static <T> ReviewSpec bound(RiskLevel risk, Class<T> type, Function<? super T, ?> project) {
        Objects.requireNonNull(type);
        Objects.requireNonNull(project);
        return new ReviewSpec(risk, type, value -> project.apply(type.cast(value)));
    }

    public RiskLevel risk() { return risk; }
    public boolean accepts(Object input) { return type == null || type.isInstance(input); }
    public boolean canDefer(Object input) { return type == null ? input == null : type.isInstance(input); }

    public ApprovalItem item(int index, ApprovalTool tool, Object input) {
        return new ApprovalItem(index, tool, projection == null ? null : Objects.requireNonNull(projection.apply(input)));
    }
}
