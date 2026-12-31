package online.putl.harness.approval;

import static online.putl.harness.approval.ApprovalDecision.*;

/** Shared across runs. Implementations must be thread-safe and must never execute the proposed operations. */
@FunctionalInterface
public interface Approval {
    ApprovalResult review(ApprovalRequest request);

    /** Must be repeatable without calling the reviewer or creating a pending record. */
    default ApprovalHint describe(ApprovalTool tool) { return ApprovalHint.CONDITIONAL; }

    static Approval manual() { return StandardApproval.MANUAL; }
    static Approval fullAccess() { return StandardApproval.FULL_ACCESS; }
}

enum StandardApproval implements Approval {
    MANUAL, FULL_ACCESS;

    @Override public ApprovalHint describe(ApprovalTool tool) {
        return this == FULL_ACCESS || tool.risk() == RiskLevel.LOW ? ApprovalHint.DIRECT : ApprovalHint.HUMAN;
    }

    @Override public ApprovalResult review(ApprovalRequest request) {
        return request.decide(item -> describe(item.tool()) == ApprovalHint.DIRECT ? ALLOW : PENDING);
    }
}
