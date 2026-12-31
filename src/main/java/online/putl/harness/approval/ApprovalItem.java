package online.putl.harness.approval;

import java.util.Objects;
import java.util.Optional;

/** A position in the original model decision. Exposes only explicitly projected review material. */
public final class ApprovalItem {
    private final int index;
    private final ApprovalTool tool;
    private final Object material;

    ApprovalItem(int index, ApprovalTool tool, Object material) {
        if (index < 0) throw new IllegalArgumentException("Invalid position");
        this.index = index;
        this.tool = Objects.requireNonNull(tool);
        this.material = material;
    }

    public int index() { return index; }
    public ApprovalTool tool() { return tool; }
    public RiskLevel risk() { return tool.risk(); }
    public <T> Optional<T> material(Class<T> type) {
        return Optional.ofNullable(material).filter(type::isInstance).map(type::cast);
    }
}
