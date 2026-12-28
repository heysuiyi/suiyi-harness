package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.*;
import static org.junit.jupiter.api.Assertions.*;

class BatchDecisionTest {
    private final AtomicInteger entered = new AtomicInteger();
    private final Tool read = new Tool(new Tool.Spec("read", "Read", Map.of("id", "key")),
            i -> true, i -> {
                entered.incrementAndGet();
                return i.call().arguments().get("id");
            });

    private Tool.Call call(int i, String key) {
        return new Tool.Call("c" + i, "read", Map.of("id", key));
    }

    private Decision.Batch batch(int turn) {
        return Decision.batch(call(2 * turn, "a"), call(2 * turn + 1, "b"));
    }

    @Test void preservesOrderedCallsPrivateInputsAndOneUsage() {
        var bound = Tool.bound(new Tool.Spec("private", "Echo size", Map.of()), String.class, x -> true,
                (i, s) -> true, (i, s, out) -> Tool.Result.next(new Observation.Output("" + s.length())));
        var one = new Decision.Use(new Tool.Call("p", "private", Map.of())).withInput("secret");
        var two = new Decision.Use(call(1, "b"));
        var calls = new ArrayList<>(List.of(one, two));
        var batch = new Decision.Batch(calls).withMetadata(42);
        calls.clear();
        var result = Harness.builder().tool(read, SERIAL).tool(bound, PARALLEL).maxCallsPerTurn(2)
                .maxToolCalls(2).model(r -> {
                    if (r.turn() == 1) return batch;
                    assertEquals(List.of("6", "b"), r.observations().stream().map(Observation::text).toList());
                    assertTrue(r.messages().stream().anyMatch(b -> b.text().contains("maxCalls=0")));
                    assertFalse(r.context().blocks().toString().contains("secret"));
                    return new Decision.Finish("ok");
                }).build().run("test");
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(42), result.metadata(Integer.class));
        assertEquals(2, result.trace().size());
        assertEquals(1, entered.get());
        assertThrows(IllegalArgumentException.class, () -> new Decision.Batch(List.of(one.withMetadata(1), two)));
        assertThrows(IllegalArgumentException.class, () -> new Decision.Batch(List.of(one)));
        assertThrows(IllegalArgumentException.class, Decision::batch);
    }

    @Test void rejectsBeforeAuthorizationOrExecution() {
        var sole = new Tool(new Tool.Spec("only", "Only", Map.of()), i -> fail(), i -> fail());
        var builder = Harness.builder().tool(read, PARALLEL).tool(sole);
        assertEquals(TOOL_LIMIT, builder.model(r -> batch(1)).build().run("test").status());
        builder.maxCallsPerTurn(2);
        assertEquals(REJECTED, builder.model(r -> Decision.batch(call(1,"a"),
                new Tool.Call("only-1", "only", Map.of()))).build().run("test").status());
        assertEquals(DUPLICATE_CALL, builder.model(r -> Decision.batch(call(1,"a"), call(1,"b")))
                .build().run("test").status());
        assertEquals(TOOL_LIMIT, builder.maxToolCalls(1).model(r -> batch(1)).build().run("test").status());
        var partial = (StreamingModelClient) (r, emit) -> {
            emit.accept("partial");
            throw new IllegalStateException();
        };
        assertEquals(MODEL_FAILED, builder.model(partial).build().run("test").status());
        assertEquals(0, entered.get());
        assertThrows(IllegalArgumentException.class, () -> builder.maxToolCalls(0));
        assertThrows(IllegalArgumentException.class, () -> builder.maxCallsPerTurn(0));
    }

    @Test void distinguishesHiddenToolsFromStructuralFailuresWithoutCallingThem() {
        var hidden = new Tool(new Tool.Spec("hidden", "secret", Map.of()), i -> fail(), i -> fail());
        var onlyRead = new Role("reader", "", Set.of("read"));
        var harness = Harness.builder().tool(read, SERIAL).tool(hidden)
                .runtime(HarnessRuntime.sequence(onlyRead)).maxCallsPerTurn(4)
                .model(r -> r.turn() == 1 ? Decision.batch(call(1,"valid"), new Tool.Call("h","hidden",Map.of()),
                        new Tool.Call("n","missing",Map.of()), new Tool.Call("b","read",Map.of()))
                        : new Decision.Finish("done")).build();
        var result = harness.run("test");
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(Observation.Status.SUCCESS, Observation.Status.DENIED, Observation.Status.DENIED,
                        Observation.Status.INVALID_ARGUMENTS),
                result.observations().stream().map(Observation::status).toList());
        assertEquals(1, entered.get());
    }

    @Test void streamAndEventsUseDecisionPositionsNotPrivateCallIds() {
        var deltas = new ArrayList<StreamDelta>();
        var events = new ArrayList<RunEvent.ToolFinished>();
        var tool = new Tool(read.spec(), i -> true, (Tool.StreamingHandler) (i, report) -> {
            report.accept("progress");
            return new Observation.Output("done");
        });
        var ws = Workspace.builder().communication(ctx -> new Communication() {
            public void progress(Role r, StreamDelta delta) { deltas.add(delta); }
        }).build();
        var agent = Harness.builder().workspace(ws).maxCallsPerTurn(2).tool(tool, SERIAL)
                .observe(event -> { if (event instanceof RunEvent.ToolFinished e) events.add(e); })
                .model((StreamingModelClient) (r, emit) -> {
                    emit.accept("thinking");
                    return r.turn() == 1 ? batch(1) : new Decision.Finish("done");
                }).build();
        assertEquals(COMPLETED, agent.run("task").status());
        assertEquals(List.of(-1, 0, 1, -1), deltas.stream().map(d -> d.index().orElse(-1)).toList());
        assertEquals(List.of(0, 1), events.stream().map(RunEvent.ToolFinished::index).toList());
        assertFalse(deltas.toString().contains("progress"));
    }

    @Test void capsAcrossStagesAndResetsOnNewRun() {
        var role = new Role("r", "", Set.of("read"));
        var agent = Harness.builder().tool(read, SERIAL).runtime(HarnessRuntime.sequence(role, role))
                .maxCallsPerTurn(2).maxToolCalls(3)
                .model(r -> r.turn()==1 ? batch(1) : new Decision.Finish("stage")).build();
        assertEquals(TOOL_LIMIT, agent.run("test").status());
        assertEquals(TOOL_LIMIT, agent.run("test").status());
        assertEquals(4, entered.get());
    }

    @Test void changingOnePrivateInputRestartsTheBatchRepetitionCount() {
        var bound = Tool.bound(new Tool.Spec("private", "Read", Map.of()), String.class, x -> true,
                (i, s) -> true, (i, s, out) -> {
                    entered.incrementAndGet();
                    assertEquals(i.call().id().startsWith("a") ? "secret1" :
                            i.call().id().matches("b[12]") ? "secret2" : "secret3", s);
                    return Tool.Result.next(new Observation.Output("same output"));
                });
        var agent = Harness.builder().tool(bound, PARALLEL).maxConcurrency(2).maxCallsPerTurn(2)
                .stopOnRepetition(2, Set.of("private")).model(r -> {
                    int t = r.turn();
                    assertFalse(r.toString().contains("secret"));
                    var a = new Decision.Use(new Tool.Call("a" + t, "private", Map.of())).withInput("secret1");
                    var b = new Decision.Use(new Tool.Call("b" + t, "private", Map.of()))
                            .withInput(t <= 2 ? "secret2" : "secret3");
                    return new Decision.Batch(List.of(a, b)).withMetadata(t);
                }).build();
        var result = agent.run("check");
        assertEquals(NO_PROGRESS, result.status());
        assertEquals(8, entered.get());
        assertEquals(List.of(1, 2, 3, 4, 5), result.metadata(Integer.class));
        assertFalse(result.observations().toString().contains("secret"));
    }

    @Test void rejectsReusedIdsBeforeRepetitionAndStopsRepeatedBatches() {
        var builder = Harness.builder().tool(read, SERIAL).maxCallsPerTurn(2)
                .stopOnRepetition(2, Set.of("read"));
        assertEquals(DUPLICATE_CALL, builder.model(r -> batch(1)).build().run("task").status());
        assertEquals(2, entered.get());
        var result = builder.model(r -> batch(r.turn())).build().run("task");
        assertEquals(NO_PROGRESS, result.status());
        assertEquals(4, result.observations().size());
    }
}
