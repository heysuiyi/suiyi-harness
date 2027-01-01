package online.putl.example.coding;

import online.putl.harness.approval.*;

import java.io.IOException;

import static online.putl.harness.approval.ApprovalDecision.*;

/** Review every eligible position before dispatch. Only low-risk reads and skill activation bypass the user. */
record Confirmation(Terminal terminal, Secrets secrets) implements Approval {
    @Override public ApprovalHint describe(ApprovalTool tool) {
        return tool.risk() == RiskLevel.LOW ? ApprovalHint.DIRECT : ApprovalHint.HUMAN;
    }

    @Override public synchronized ApprovalResult review(ApprovalRequest request) {
        return request.decide(item -> {
            if (describe(item.tool()) == ApprovalHint.DIRECT) return ALLOW;
            if (!terminal.interactive() || request.cancelled().getAsBoolean()) return DENY;
            String preview = item.material(String.class).orElse("");
            if (preview.isBlank()) {
                terminal.log("No safe preview. Check the path, file size and exact match.");
                return DENY;
            }
            try {
                secrets.check(preview);
                terminal.log("\n------ Requested operation " + (item.index() + 1) + " ------");
                terminal.log("    " + preview.replace("\r", "\\r").replace("\n", "\n    "));
                String answer = terminal.ask("------ Allow once? Type yes to proceed [no] ------ ");
                return "yes".equals(answer) && !request.cancelled().getAsBoolean() ? ALLOW : DENY;
            } catch (IOException withheld) {
                return DENY;
            }
        });
    }
}
