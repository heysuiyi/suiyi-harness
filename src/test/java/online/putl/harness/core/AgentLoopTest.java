package online.putl.harness.core;

import online.putl.harness.*;
import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.LoopFixture.*;
import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentLoopTest {
    final ArtifactStore space = new ArtifactStore(Map.of());
    final Role producer = new Role("producer", "role", Set.of("check"), Set.of("result"), Set.of("result"));
    final AtomicInteger calls = new AtomicInteger();
    final ToolRegistry tools = new ToolRegistry(List.of(Tool.of(spec("check", "Inspect"), i -> true, i -> {
                calls.incrementAndGet();
                return "sensitive output";
            })));
    final Decision.Use use = useTool("call", "check");

    LoopFixture runtime(int budget) {
        return new LoopFixture(space, blocks(budget));
    }

    AgentLoop loop(DecisionSource client) {
        return runtime(50).loop(producer, Environment.empty(), tools, client);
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
            var result = agent.run("inspect", 2).result();
            assertEquals(COMPLETED, result.status());
            assertEquals(i, result.committedVersion().orElseThrow());
            assertEquals(2, result.trace().size());
            assertEquals("sensitive output", result.observations().get(0).text());
            assertFalse(result.trace().toString().contains("sensitive output"));
        }
    }

    @Test void cancellationAndTurnLimitStopFurtherActions() {
        assertEquals(CANCELLED, loop(r -> fail()).run("inspect", 2, () -> true).result().status());
        var stop = new AtomicBoolean();
        var agent = loop(r -> { stop.set(true); return use; });
        assertEquals(CANCELLED, agent.run("inspect", 2, stop::get).result().status());
        assertEquals(0, calls.get());
        assertEquals(TURN_LIMIT, loop(r -> use).run("inspect", 1).result().status());
        assertEquals(1, calls.get());
        assertThrows(IllegalArgumentException.class, () -> agent.run("inspect", 0).result());
    }

    @Test void cannotReplayToolIdsOrProceedWithoutLatestEvidence() {
        assertEquals(DUPLICATE_CALL, loop(r -> use).run("inspect", 3).result().status());
        assertEquals(1, calls.get());
        var small = runtime(4).loop(producer, Environment.empty(), tools, r -> use);
        var result = small.run("inspect", 3).result();
        assertEquals(CONTEXT_LIMIT, result.status());
        assertEquals(1, result.trace().size());
        assertEquals(2, calls.get());
    }

    @Test void canRecoverFromToolDenialAndAskForInput() {
        var agent = loop(r -> {
            if (r.turn() == 1) return useTool("bad", "hidden");
            assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
            return new Decision.Ask("Which item?");
        });
        var result = agent.run("inspect", 2).result();
        assertEquals(NEEDS_INPUT, result.status());
        assertEquals("Which item?", result.message());
        assertTrue(result.committedVersion().isEmpty());
        assertEquals(0, space.snapshot().version());
    }

    @Test void requestChecksComposeAndCannotSendStaleInputs() {
        var guarded = loop(r -> fail()).authorizingRequests(r -> false)
                .authorizingRequests(r -> fail()).requiring((r, f) -> true).observing(event -> {});
        var denied = guarded.run("inspect", 1).result();
        assertEquals(DENIED, denied.status());
        assertTrue(denied.trace().isEmpty());

        var conflict = loop(r -> fail()).authorizingRequests(r -> {
            space.commit(space.snapshot().version(), producer, Map.of("result", "newer"));
            return true;
        }).run("inspect", 1).result();
        assertEquals(CONFLICT, conflict.status());
        assertTrue(conflict.trace().isEmpty());
    }

    @Test void rejectsStaleActionsBeforeWritingOrCallingTools() {
        for (Decision decision : List.of(use, new Decision.Finish("stale", Map.of("result", "stale")))) {
            var agent = loop(r -> {
                space.commit(space.snapshot().version(), producer, Map.of("result", "newer"));
                return decision;
            });
            assertEquals(CONFLICT, agent.run("inspect", 2).result().status());
        }
        assertEquals(0, calls.get());
        assertEquals("newer", space.snapshot().artifacts().get("result"));
    }

    @Test void forbiddenWriteLeavesNoPartialChanges() {
        var agent = loop(r -> new Decision.Finish("update", Map.of("result", "v1", "private", "x")));
        assertEquals(DENIED, agent.run("inspect", 1).result().status());
        assertEquals(0, space.snapshot().version());
    }

    @Test void concurrentChangeDuringToolInvalidatesTheEntireRun() {
        var editingTool = Tool.of(spec("check", "Inspect"), i -> true, i -> {
            space.commit(space.snapshot().version(), producer, Map.of("result", "newer"));
            return "old evidence";
        });
        var agent = runtime(50).loop(producer, editingTool, r -> {
            assertEquals(1, r.turn(), "Stale evidence must not reach another model decision");
            return use;
        });
        var result = agent.run("inspect", 2).result();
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
        }).run("inspect", 3).result();
        assertEquals(MODEL_FAILED, failed.status());
        assertFalse(failed.message().contains("private-token"));
        assertEquals(1, failed.observations().size());
        assertEquals(2, failed.trace().size());

        var inspected = new AtomicBoolean();
        var broken = runtime(50).loop(producer, () -> {
            if (inspected.getAndSet(true)) throw new IllegalStateException("private-token");
            return Environment.empty().inspect();
        }, tools, request -> use).run("inspect", 2).result();
        assertEquals(RUNTIME_FAILED, broken.status());
        assertEquals(1, broken.observations().size());
        assertEquals(1, broken.trace().size());
    }

    @Test void aResourceGrantedMidDecisionCannotEnableAnUnlistedCall() {
        var available = new AtomicBoolean(false);
        var tool = Tool.of(spec("check", "Inspect"), i -> true, i -> fail());
        var agent = Harness.builder().tool(tool).workspace(c -> c.contribute(view -> {
            if (!available.get()) view.disable("check");
        })).decisions(r -> {
            if (r.turn() == 1) {
                assertTrue(r.tools().isEmpty());
                available.set(true);
                return use;
            }
            assertEquals(List.of(tool.spec()), r.tools());
            assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
            return new Decision.Finish("done");
        }).maxTurns(2).build();
        assertEquals(COMPLETED, agent.run("inspect").result().status());
    }
}
