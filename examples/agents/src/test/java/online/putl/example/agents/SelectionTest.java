package online.putl.example.agents;

import online.putl.harness.Harness;
import online.putl.harness.Workspace;
import online.putl.harness.agent.AgentDefinition;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SelectionTest {
    private final Article article = new Article("42", "alice", "重复，私有信息，重复");
    private final ArrayList<TurnRequest> requests = new ArrayList<>();

    private WritingAgent writer() throws Exception {
        return new AgentConfiguration(Map.of("primary", r -> {
            requests.add(r);
            return new Decision.Finish("替换");
        })).writingAgent(new ProposalService());
    }

    @Test void selectionDoesNotStartAChatAndOnlyTheOriginalRangeCanBeChanged() throws Exception {
        var writer = writer();
        var selection = article.select("alice", 1, 8, 10, "重复");
        assertTrue(requests.isEmpty());
        var preview = writer.polish(selection);
        assertEquals(1, requests.size());
        var edit = requests.get(0);
        assertEquals("writing", edit.context().roleId());
        assertTrue(edit.tools().isEmpty());
        assertTrue(edit.messages().stream().anyMatch(b -> b.source().equals("@rule/agent/skill/polish")));
        assertFalse(edit.toString().contains("私有信息"));
        assertEquals(1, article.open("alice").original().version());
        writer.chat(new WritingAgent.ChatInput(article.open("alice"), "hello", false, null));
        assertEquals(2, requests.size());
        assertEquals("writing", requests.get(1).context().roleId());
        assertFalse(requests.get(1).toString().contains("polish"));
        assertFalse(requests.get(1).toString().contains("重复"));
        assertFalse(preview.apply("bob"));
        assertTrue(preview.apply("alice"));
        assertEquals(new Article.Snapshot(2, "重复，私有信息，替换"), article.open("alice").original());
        assertFalse(preview.apply("alice"));
        assertThrows(IllegalStateException.class, () -> writer.polish(selection));
        assertEquals(2, requests.size());
    }

    @Test void invalidSelectionDoesNotSendAndRevocationPreventsApplyingPreview() throws Exception {
        var writer = writer();
        assertThrows(IllegalArgumentException.class, () -> article.select("alice", 1, 0, 0, ""));
        assertThrows(IllegalArgumentException.class, () -> article.select("alice", 1, 0, 2, "错位"));
        assertThrows(IllegalStateException.class, () -> article.select("alice", 0, 0, 2, "重复"));
        assertTrue(requests.isEmpty());
        var selection = article.select("alice", 1, 0, 2, "重复");
        var preview = writer.polish(selection);
        article.revokeEditing();
        assertFalse(preview.apply("alice"));
        assertEquals(1, article.open("alice").original().version());
    }

    @Test void zeroToolModuleBlocksEvenAnAccidentallyRegisteredWriteTool() {
        var write = Tool.of(new Tool.Spec("write", "Write", Map.of()), i -> true, i -> fail());
        var result = Harness.builder().agent(new AgentDefinition("approval", "Review"))
                .workspace(Workspace.builder().install(ArticleModules.NO_TOOLS).tool(write).build())
                .maxTurns(1).decisions(r -> {
                    assertTrue(r.tools().isEmpty());
                    return WritingExample.use("write", Map.of());
                }).build().run("review").result();
        assertEquals(Observation.Status.DENIED, result.observations().get(0).status());
    }
}
