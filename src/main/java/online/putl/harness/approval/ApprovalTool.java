package online.putl.harness.approval;

import online.putl.harness.runtime.tool.ExecutionMode;

import java.util.Objects;

/** Only the public description of a tool visible on this particular turn. */
public record ApprovalTool(String name, String description, RiskLevel risk, ExecutionMode mode) {
    public ApprovalTool {
        Objects.requireNonNull(name);
        Objects.requireNonNull(description);
        Objects.requireNonNull(risk);
        Objects.requireNonNull(mode);
    }
}
