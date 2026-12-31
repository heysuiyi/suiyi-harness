package online.putl.harness.approval;

import online.putl.harness.runtime.tool.Tool;

/** Safe to offer to the host UI after filtering for the current user. */
public record ApprovalDescriptor(String id, String name, String description) {
    public ApprovalDescriptor {
        if (id == null || name == null || name.isBlank()
                || description == null || description.isBlank()) {
            throw new IllegalArgumentException("Invalid approval descriptor");
        }
        Tool.validateName(id);
    }
}
