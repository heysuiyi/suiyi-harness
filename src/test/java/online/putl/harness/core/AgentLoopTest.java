package online.putl.harness.core;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentLoopTest {
    final Workspace space = new Workspace("goal", "rules", Map.of());
    final Role producer = new Role("producer", "role", Set.of("result"), Set.of("result"));
    final AgentProfile profile = new AgentProfile(producer, Set.of("check"));
    final AtomicInteger calls = new AtomicInteger();
    final ToolRegistry tools = new ToolRegistry(List.of(new Tool(
            new Tool.Spec("check", "Inspect", Map.of()), i -> true, i -> {
                calls.incrementAndGet();
                return "sensitive output";
            })));
    final Decision.Use use = new Decision.Use(new Tool.Call("call", "check", Map.of()));

    AgentRuntime runtime(int budget) {
        return new AgentRuntime(space, new ContextAssembler(budget, b -> 1, List.of()));
    }

    AgentLoop loop(ModelClient client) {
        return runtime(50).agent(profile, Environment.empty(), tools, client);
    }

    @Test void repeatedRunsHaveIndependentStateAndTracesWithoutPayloads() {
        var agent = loop(request -> {
            if (request.turn() == 1) {
                assertTrue(request.observations().isEmpty());
                return use;
            }
            return new Decision.Finish("done", Map.of("result", "ok"));
        });
        for (int i = 1; i <= 2; i++) {
            var result = agent.run("inspect", 2);
            assertEquals(COMPLETED, result.status());
            assertEquals(i, result.committedVersion().orElseThrow());
            assertEquals(2, result.trace().size());
            assertEquals("sensitive output", result.observations().get(0).text());
            assertFalse(result.trace().toString().contains("sensitive output"));
        }
    }

    @Test void cancellationAndTurnLimitStopFurtherActions() {
        assertEquals(CANCELLED, loop(r -> fail()).run("inspect", 2, () -> true).status());
        var stop = new AtomicBoolean();
        var agent = loop(r -> { stop.set(true); return use; });
        assertEquals(CANCELLED, agent.run("inspect", 2, stop::get).status());
        assertEquals(0, calls.get());
        assertEquals(TURN_LIMIT, loop(r -> use).run("inspect", 1).status());
        assertEquals(1, calls.get());
        assertThrows(IllegalArgumentException.class, () -> agent.run("inspect", 0));
    }

    @Test void cannotReplayToolIdsOrProceedWithoutLatestEvidence() {
        assertEquals(DUPLICATE_CALL, loop(r -> use).run("inspect", 3).status());
        assertEquals(1, calls.get());
        var small = runtime(6).agent(profile, Environment.empty(), tools, r -> use);
        var result = small.run("inspect", 3);
        assertEquals(CONTEXT_LIMIT, result.status());
        assertEquals(1, result.trace().size());
        assertEquals(2, calls.get());
    }

    @Test void canRecoverFromToolDenialAndAskForInput() {
        var agent = loop(r -> {
            if (r.turn() == 1) return new Decision.Use(new Tool.Call("bad", "hidden", Map.of()));
            assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
            return new Decision.Ask("Which item?");
        });
        var result = agent.run("inspect", 2);
        assertEquals(NEEDS_INPUT, result.status());
        assertEquals("Which item?", result.message());
        assertTrue(result.committedVersion().isEmpty());
        assertEquals(0, space.snapshot().version());
    }

    @Test void requestChecksComposeAndCannotSendStaleInputs() {
        var guarded = loop(r -> fail()).authorizingRequests(r -> false)
                .authorizingRequests(r -> fail()).requiring((r, f) -> true).observing(event -> {});
        var denied = guarded.run("inspect", 1);
        assertEquals(DENIED, denied.status());
        assertTrue(denied.trace().isEmpty());

        var conflict = loop(r -> fail()).authorizingRequests(r -> {
            runtime(20).run(producer, "update", ctx -> Map.of("result", "newer"));
            return true;
        }).run("inspect", 1);
        assertEquals(CONFLICT, conflict.status());
        assertTrue(conflict.trace().isEmpty());
    }

    @Test void rejectsStaleActionsBeforeWritingOrCallingTools() {
        for (Decision decision : List.of(use, new Decision.Finish("stale", Map.of("result", "stale")))) {
            var agent = loop(r -> {
                runtime(20).run(producer, "intervening edit", ctx -> Map.of("result", "newer"));
                return decision;
            });
            assertEquals(CONFLICT, agent.run("inspect", 2).status());
        }
        assertEquals(0, calls.get());
        assertEquals("newer", space.snapshot().artifacts().get("result"));
    }

    @Test void forbiddenWriteLeavesNoPartialChanges() {
        var agent = loop(r -> new Decision.Finish("update", Map.of("result", "v1", "private", "x")));
        assertEquals(DENIED, agent.run("inspect", 1).status());
        assertEquals(0, space.snapshot().version());
    }

    @Test void concurrentChangeDuringToolInvalidatesTheEntireRun() {
        var editingTool = new Tool(new Tool.Spec("check", "Inspect", Map.of()), i -> true, i -> {
            runtime(20).run(producer, "external revision", ctx -> Map.of("result", "newer"));
            return "old evidence";
        });
        var agent = runtime(50).agent(profile, Environment.empty(), new ToolRegistry(List.of(editingTool)), r -> {
            assertEquals(1, r.turn(), "Stale evidence must not reach another model decision");
            return use;
        });
        var result = agent.run("inspect", 2);
        assertEquals(CONFLICT, result.status());
        assertEquals(1, result.observations().size());
        assertEquals("newer", space.snapshot().artifacts().get("result"));
    }

    @Test void preservesHistoryOnClientOrEnvironmentFailureWithoutExposingExceptionMessages() {
        var failed = loop(request -> {
            if (request.turn() == 1) {
                assertTrue(request.messages().stream().anyMatch(block -> block.text().contains("turn=1/3")
                        && block.text().contains("writable=[result]")));
                return use;
            }
            throw new IllegalStateException("private-token");
        }).run("inspect", 3);
        assertEquals(MODEL_FAILED, failed.status());
        assertFalse(failed.message().contains("private-token"));
        assertEquals(1, failed.observations().size());
        assertEquals(2, failed.trace().size());

        var inspected = new AtomicBoolean();
        var broken = runtime(50).agent(profile, () -> {
            if (inspected.getAndSet(true)) throw new IllegalStateException("private-token");
            return Environment.empty().inspect();
        }, tools, request -> use).run("inspect", 2);
        assertEquals(RUNTIME_FAILED, broken.status());
        assertEquals(1, broken.observations().size());
        assertEquals(1, broken.trace().size());
    }

    @Test void aResourceGrantedMidDecisionCannotEnableAnUnlistedCall() {
        var available = new AtomicBoolean(false);
        var tool = new Tool(new Tool.Spec("check", "Inspect", Map.of()), i -> true, i -> fail());
        var registry = new ToolRegistry(List.of(tool), (s, p) -> available.get());
        var agent = runtime(50).agent(profile, Environment.empty(), registry, r -> {
            if (r.turn() == 1) {
                assertTrue(r.tools().isEmpty());
                available.set(true);
                return use;
            }
            assertEquals(List.of(tool.spec()), r.tools());
            assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
            return new Decision.Finish("done");
        });
        assertEquals(COMPLETED, agent.run("inspect", 2).status());
    }
}
