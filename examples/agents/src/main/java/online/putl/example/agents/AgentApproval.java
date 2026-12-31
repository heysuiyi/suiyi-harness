package online.putl.example.agents;

import online.putl.harness.approval.*;
import online.putl.harness.core.Deadline;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static online.putl.harness.approval.ApprovalDecision.*;
import static online.putl.harness.core.RunResult.Status.*;

/** Application extension. Each delegated decision uses an isolated one-turn, tool-free session. */
record AgentApproval(DraftEdits service, ApprovalAgent reviewer, Supplier<BooleanSupplier> timer) implements Approval {
    AgentApproval(DraftEdits service, ApprovalAgent reviewer, Duration timeout) {
        this(service, reviewer, () -> Deadline.after(timeout));
    }

    @Override public ApprovalHint describe(ApprovalTool tool) {
        return switch (tool.risk()) {
            case LOW -> ApprovalHint.DIRECT;
            case NORMAL -> ApprovalHint.CONDITIONAL;
            case HIGH -> ApprovalHint.HUMAN;
        };
    }

    @Override public ApprovalResult review(ApprovalRequest request) {
        var deadline = timer.get();
        return request.decide(item -> switch (item.risk()) {
            case LOW -> ALLOW;
            case NORMAL -> evaluate(request, item.material(DraftEdits.Fix.class).orElseThrow(), deadline);
            case HIGH -> PENDING;
        });
    }

    private ApprovalDecision evaluate(ApprovalRequest request, DraftEdits.Fix fix, BooleanSupplier deadline) {
        if (request.cancelled().getAsBoolean()) throw new CancellationException();
        if (!service.editable(fix)) return DENY;
        if (!service.delegated(fix) || deadline.getAsBoolean()) return PENDING;
        var material = new ApprovalAgent.Material("只修正开头的错别字", fix.target().version(),
                fix.before(), fix.after(), () -> service.delegated(fix),
                () -> deadline.getAsBoolean() || request.cancelled().getAsBoolean());
        ApprovalAgent.ReviewOutcome result;
        try {
            result = reviewer.review(material);
        } catch (CancellationException stopped) {
            if (!deadline.getAsBoolean()) throw stopped;
            return service.delegated(fix) ? PENDING : DENY;
        } catch (RuntimeException unavailable) {
            return service.delegated(fix) ? PENDING : DENY;
        }
        if (request.cancelled().getAsBoolean()) throw new CancellationException();
        if (!service.delegated(fix) || result.status() == DENIED) return DENY;
        if (deadline.getAsBoolean()) return PENDING;
        if (result.status() == CANCELLED) throw new CancellationException();
        if (result.status() != COMPLETED) return PENDING;
        return result.opinion().filter(ApprovalAgent.Opinion::valid).map(opinion -> switch (opinion.verdict()) {
            case PASS -> ALLOW;
            case REJECT -> DENY;
            case ASK_USER -> PENDING;
        }).orElse(PENDING);
    }
}
