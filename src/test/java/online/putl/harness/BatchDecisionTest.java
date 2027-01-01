package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.StreamingDecisionSource;
import online.putl.harness.core.StreamDelta;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.runtime.tool.ExecutionMode.*;
import static org.junit.jupiter.api.Assertions.*;

class BatchDecisionTest {
    private final AtomicInteger entered = new AtomicInteger();
    private final Tool<Void> read = Tool.of(new Tool.Spec("read", "Read", Map.of("id", "key")),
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
        var bound = Tool.bound(spec("private", "Echo size"), String.class, x -> true,
                (i, s) -> true, (i, s, out) -> Tool.Result.next(new Observation.Output("" + s.length())));
        var one = useTool("p", "private").withInput("secret");
        var two = new Decision.Use(call(1, "b"));
        var calls = new ArrayList<>(List.of(one, two));
        var batch = new Decision.Batch(calls).withMetadata(42);
        calls.clear();
        var result = Harness.builder().tool(read, SERIAL).tool(bound, PARALLEL).maxCallsPerTurn(2)
                .maxToolCalls(2).decisions(r -> {
                    if (r.turn() == 1) return batch;
                    assertEquals(List.of("6", "b"), r.observations().stream().map(Observation::text).toList());
                    assertTrue(r.messages().stream().anyMatch(b -> b.text().contains("maxCalls=0")));
                    assertFalse(r.context().blocks().toString().contains("secret"));
                    return new Decision.Finish("ok");
                }).build().run("test").result();
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(42), result.metadata(Integer.class));
        assertEquals(2, result.trace().size());
        assertEquals(1, entered.get());
        assertThrows(IllegalArgumentException.class, () -> new Decision.Batch(List.of(one.withMetadata(1), two)));
        assertThrows(IllegalArgumentException.class, () -> new Decision.Batch(List.of(one)));
        assertThrows(IllegalArgumentException.class, Decision::batch);
    }

    @Test void rejectsBeforeAuthorizationOrExecution() {
        var sole = Tool.of(spec("only", "Only"), i -> fail(), i -> fail());
        var builder = Harness.builder().tool(read, PARALLEL).tool(sole);
        assertEquals(TOOL_LIMIT, builder.decisions(r -> batch(1)).build().run("test").result().status());
        builder.maxCallsPerTurn(2);
        assertEquals(REJECTED, builder.decisions(r -> Decision.batch(call(1,"a"),
                new Tool.Call("only-1", "only", Map.of()))).build().run("test").result().status());
        assertEquals(DUPLICATE_CALL, builder.decisions(r -> Decision.batch(call(1,"a"), call(1,"b")))
                .build().run("test").result().status());
        assertEquals(TOOL_LIMIT, builder.maxToolCalls(1).decisions(r -> batch(1)).build().run("test").result().status());
        var partial = (StreamingDecisionSource) (r, emit) -> {
            emit.accept("partial");
            throw new IllegalStateException();
        };
        assertEquals(MODEL_FAILED, builder.decisions(partial).build().run("test").result().status());
        assertEquals(0, entered.get());
        assertThrows(IllegalArgumentException.class, () -> builder.maxToolCalls(0));
        assertThrows(IllegalArgumentException.class, () -> builder.maxCallsPerTurn(0));
    }

    @Test void distinguishesHiddenToolsFromStructuralFailuresWithoutCallingThem() {
        var hidden = Tool.of(spec("hidden", "secret"), i -> fail(), i -> fail());
        var onlyRead = new Role("reader", "", Set.of("read"));
        var harness = Harness.builder().tool(read, SERIAL).tool(hidden)
                .runtime(HarnessRuntime.sequence(onlyRead)).maxCallsPerTurn(4)
                .decisions(r -> r.turn() == 1 ? Decision.batch(call(1,"valid"), new Tool.Call("h","hidden",Map.of()),
                        new Tool.Call("n","missing",Map.of()), new Tool.Call("b","read",Map.of()))
                        : new Decision.Finish("done")).build();
        var result = harness.run("test").result();
        assertEquals(COMPLETED, result.status());
        assertEquals(List.of(Observation.Status.SUCCESS, Observation.Status.DENIED, Observation.Status.DENIED,
                        Observation.Status.INVALID_ARGUMENTS),
                result.observations().stream().map(Observation::status).toList());
        assertEquals(1, entered.get());
    }

    @Test void streamAndEventsUseDecisionPositionsNotPrivateCallIds() {
        var deltas = new ArrayList<StreamDelta>();
        var events = new ArrayList<RunEvent.ToolFinished>();
        var tool = Tool.of(read.spec(), i -> true, (Tool.StreamingHandler) (i, report) -> {
            report.accept("progress");
            return new Observation.Output("done");
        });
        var ws = Workspace.builder().communication(ctx -> new Communication() {
            public void progress(Role r, StreamDelta delta) { deltas.add(delta); }
        }).build();
        var agent = Harness.builder().workspace(ws).maxCallsPerTurn(2).tool(tool, SERIAL)
                .observe(event -> { if (event instanceof RunEvent.ToolFinished e) events.add(e); })
                .decisions((StreamingDecisionSource) (r, emit) -> {
                    emit.accept("thinking");
                    return r.turn() == 1 ? batch(1) : new Decision.Finish("done");
                }).build();
        assertEquals(COMPLETED, agent.run("task").result().status());
        assertEquals(List.of(-1, 0, 1, -1), deltas.stream().map(d -> d.index().orElse(-1)).toList());
        assertEquals(List.of(0, 1), events.stream().map(RunEvent.ToolFinished::index).toList());
        assertFalse(deltas.toString().contains("progress"));
    }

    @Test void capsAcrossStagesAndResetsOnNewRun() {
        var role = new Role("r", "", Set.of("read"));
        var agent = Harness.builder().tool(read, SERIAL).runtime(HarnessRuntime.sequence(role, role))
                .maxCallsPerTurn(2).maxToolCalls(3)
                .decisions(r -> r.turn()==1 ? batch(1) : new Decision.Finish("stage")).build();
        assertEquals(TOOL_LIMIT, agent.run("test").result().status());
        assertEquals(TOOL_LIMIT, agent.run("test").result().status());
        assertEquals(4, entered.get());
    }

    @Test void changingOnePrivateInputRestartsTheBatchRepetitionCount() {
        var bound = Tool.bound(spec("private", "Read"), String.class, x -> true,
                (i, s) -> true, (i, s, out) -> {
                    entered.incrementAndGet();
                    assertEquals(i.call().id().startsWith("a") ? "secret1" :
                            i.call().id().matches("b[12]") ? "secret2" : "secret3", s);
                    return Tool.Result.next(new Observation.Output("same output"));
                });
        var agent = Harness.builder().tool(bound, PARALLEL).maxConcurrency(2).maxCallsPerTurn(2)
                .stopOnRepetition(2, Set.of("private")).decisions(r -> {
                    int t = r.turn();
                    assertFalse(r.toString().contains("secret"));
                    var a = useTool("a" + t, "private").withInput("secret1");
                    var b = useTool("b" + t, "private")
                            .withInput(t <= 2 ? "secret2" : "secret3");
                    return new Decision.Batch(List.of(a, b)).withMetadata(t);
                }).build();
        var result = agent.run("check").result();
        assertEquals(NO_PROGRESS, result.status());
        assertEquals(8, entered.get());
        assertEquals(List.of(1, 2, 3, 4, 5), result.metadata(Integer.class));
        assertFalse(result.observations().toString().contains("secret"));
    }

    @Test void rejectsReusedIdsBeforeRepetitionAndStopsRepeatedBatches() {
        var builder = Harness.builder().tool(read, SERIAL).maxCallsPerTurn(2)
                .stopOnRepetition(2, Set.of("read"));
        assertEquals(DUPLICATE_CALL, builder.decisions(r -> batch(1)).build().run("task").result().status());
        assertEquals(2, entered.get());
        var result = builder.decisions(r -> batch(r.turn())).build().run("task").result();
        assertEquals(NO_PROGRESS, result.status());
        assertEquals(4, result.observations().size());
    }
}
