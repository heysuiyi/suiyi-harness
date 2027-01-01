package online.putl.example.agents;

import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static online.putl.example.agents.ApprovalAgent.Verdict.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalAgentTest {
    private static final ApprovalAgent.Material INPUT =
            new ApprovalAgent.Material("检查开头", 12, "以经", "已经", () -> true);

    private static ApprovalAgent approval(DecisionSource model) throws Exception {
        return new AgentConfiguration(Map.of("approver", model)).approvalAgent();
    }

    @Test void theOnlyModelInputsAreApprovalMaterialsAndTheTask() throws Exception {
        var opinion = new ApprovalAgent.Opinion(REJECT, "需确认原意");
        var outcome = approval(r -> {
            assertEquals("approval", r.context().roleId());
            assertTrue(r.tools().isEmpty());
            assertTrue(r.observations().isEmpty());
            assertEquals(4, r.messages().stream().filter(b -> b.source().startsWith("proposal/")).count());
            assertTrue(r.messages().stream().anyMatch(b -> b.text().equals("检查开头")));
            return new Decision.Finish("PASS").withValue(opinion);
        }).review(INPUT);
        assertEquals(COMPLETED, outcome.status());
        assertEquals(opinion, outcome.opinion().orElseThrow());
    }

    @Test void neitherTextNorMetadataNorAnIncompleteOpinionCanAuthorizeAnEdit() throws Exception {
        var pass = new ApprovalAgent.Opinion(PASS, "yes");
        for (var finish : new Decision.Finish[]{
                new Decision.Finish("PASS").withMetadata(pass),
                new Decision.Finish("ok").withValue("PASS"),
                new Decision.Finish("ok").withValue(new ApprovalAgent.Opinion(PASS, ""))}) {
            var outcome = approval(r -> finish).review(INPUT);
            assertEquals(REJECTED, outcome.status());
            assertTrue(outcome.opinion().isEmpty());
        }
    }

    @Test void deniedMaterialsNeverReachTheApprovalModel() throws Exception {
        var denied = approval(r -> fail()).review(new ApprovalAgent.Material("x", 1, "a", "b", () -> false));
        assertEquals(DENIED, denied.status());
        assertTrue(denied.opinion().isEmpty());
    }
}
