package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.StreamingModelClient;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class HarnessRequestBudgetTest {
    @Test void countsHostEncodingAndRetainsTheEntireReadWhenTheNextInputCannotFit() {
        String excerpt = "章节 \"A\" 📖";
        var read = new Tool(new Tool.Spec("read", "读取正文", Map.of()), i -> true, i -> excerpt);
        var estimates = new ArrayList<Integer>();
        var result = Harness.builder().tool(read).maxTurns(2)
                .requestBudget(128, 48, request -> {
                    var body = request.observations().isEmpty() ? "" : request.observations().get(0).text();
                    String encoded = "{\"text\":\"" + body.replace("\"", "\\\"") + "\"}";
                    int cost = ("Host template + prior messages\n" + request.tools().get(0).describe()
                            + "\n" + request.messages().get(0).text() + "\n" + encoded).getBytes(UTF_8).length;
                    estimates.add(cost);
                    return cost;
                })
                .model(request -> {
                    assertEquals(1, request.turn());
                    return new Decision.Use(new Tool.Call("first", "read", Map.of()));
                }).build().run("检查");
        assertEquals(2, estimates.size());
        assertTrue(estimates.get(0) <= 80 && estimates.get(1) > 80);
        assertEquals(CONTEXT_LIMIT, result.status());
        assertEquals(1, result.trace().size());
        assertEquals(excerpt, result.observations().get(0).text());
    }

    @Test void appliesTheBudgetToEveryStreamingStageBeforeSendingIt() {
        var estimates = new ArrayList<String>();
        var author = new Role("author", "", Set.of());
        var editor = new Role("editor", "", Set.of());
        StreamingModelClient client = (request, emit) -> {
            assertEquals("author", request.context().roleId());
            emit.accept("preview");
            return new Decision.Finish("done");
        };
        var result = Harness.builder().model(client).runtime(HarnessRuntime.sequence(author, editor))
                .workspace(w -> w.communication(new Communication() {}))
                .requestBudget(10, 2, request -> {
                    estimates.add(request.context().roleId());
                    return estimates.size() == 1 ? 8 : 9;
                }).build().run("write");
        assertEquals(List.of("author", "editor"), estimates);
        assertEquals(CONTEXT_LIMIT, result.status());
        assertTrue(result.trace().isEmpty());
    }

    @Test void rejectsInvalidConfigurationAndDoesNotDispatchOnEstimationFailure() {
        var builder = Harness.builder().model(request -> fail());
        assertThrows(IllegalArgumentException.class, () -> builder.requestBudget(0, 0, r -> 0));
        assertThrows(IllegalArgumentException.class, () -> builder.requestBudget(10, -1, r -> 0));
        assertThrows(IllegalArgumentException.class, () -> builder.requestBudget(10, 11, r -> 0));
        assertThrows(NullPointerException.class, () -> builder.requestBudget(10, 0, null));
        var broken = builder.requestBudget(10, 0, request -> {
            throw new IllegalStateException("private");
        }).build();
        var denied = builder.requestBudget(10, 0, request -> fail())
                .workspace(w -> w.authorizingRequests(r -> false)).build();
        assertEquals(DENIED, denied.run("read").status());
        var result = broken.run("read");
        assertEquals(RUNTIME_FAILED, result.status());
        assertTrue(result.trace().isEmpty());
        assertFalse(result.message().contains("private"));
    }
}
