package online.putl.harness.core;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.environment.Environment;
import online.putl.harness.runtime.memory.ObservationRenderer;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class RepetitionGuardTest {
    private final AtomicInteger calls = new AtomicInteger();
    private final Set<String> reads = Set.of("read");

    private AgentLoop loop(Tool.Handler handler, ModelClient client) {
        var profile = new AgentProfile(new Role("reader", "inspect", Set.of(), Set.of()), reads);
        var tool = new Tool(new Tool.Spec("read", "read", Map.of("start", "offset", "version", "revision")),
                i -> true, handler);
        var runtime = new AgentRuntime(new Workspace("check", "", Map.of()),
                new ContextAssembler(7, b -> 1, List.of()), ObservationRenderer.excerpt(2, 2));
        return runtime.agent(profile, Environment.empty(), new ToolRegistry(List.of(tool)), client);
    }

    private Decision.Use use(int id, String version, int start) {
        return new Decision.Use(new Tool.Call("id-" + id, "read",
                Map.of("version", version, "start", Integer.toString(start))));
    }

    @Test void stopsBeforeDispatchAndKeepsActualCallsEvenWhenOlderInputWasOmitted() {
        var events = new ArrayList<RunEvent>();
        var base = loop(i -> { calls.incrementAndGet(); return "unchanged"; }, r -> use(r.turn(), "v1", 0));
        var guarded = base.stoppingOnRepetition(2, reads).requiring((r, f) -> true)
                .authorizingRequests(r -> true).observing(events::add);
        for (int run = 1; run <= 2; run++) {
            events.clear();
            var result = guarded.run("inspect", 5);
            assertEquals(NO_PROGRESS, result.status());
            assertEquals(3, result.trace().size());
            assertEquals(List.of("@observation/1"), result.trace().get(2).omitted());
            assertEquals(2, result.observations().size());
            assertEquals(2 * run, calls.get());
            assertEquals(2, events.stream().filter(RunEvent.ToolFinished.class::isInstance).count());
            assertEquals(3, assertInstanceOf(RunEvent.Finished.class, events.get(3)).modelCalls());
            assertTrue(result.committedVersion().isEmpty());
        }
        assertEquals(TURN_LIMIT, base.run("inspect", 4).status());
        assertEquals(TURN_LIMIT, base.stoppingOnRepetition(2, Set.of("other")).run("poll", 4).status());
        assertThrows(IllegalArgumentException.class, () -> base.stoppingOnRepetition(1, reads));
    }

    @Test void changingParametersOrFinishingAfterTwoEqualResultsIsAllowed() {
        var result = loop(i -> "same", r -> switch (r.turn()) {
            case 1, 2 -> use(r.turn(), "v1", 0);
            case 3, 4 -> use(r.turn(), "v1", 10);
            case 5, 6 -> use(r.turn(), "v2", 10);
            default -> new Decision.Finish("ok");
        }).stoppingOnRepetition(2, reads).run("inspect", 7);
        assertEquals(COMPLETED, result.status());
        assertEquals(6, result.observations().size());
    }

    @Test void comparesOriginalContentAndEvidenceEvenIfThePreviewIsIdentical() {
        Tool.Reader reader = i -> {
            int index = calls.incrementAndGet();
            var span = new TextEvidence("input", index < 3 ? "v1" : "v2", "text", 0, 3, 0);
            return new Observation.Output(index == 1 ? "a1b" : "a2b", List.of(span));
        };
        var result = loop(reader, r -> use(r.turn(), "", 0)).stoppingOnRepetition(2, reads).run("inspect", 6);
        assertEquals(NO_PROGRESS, result.status());
        assertEquals(4, calls.get());
    }

    @Test void failuresBreakTheSequenceAndDuplicateIdsTakePrecedence() {
        var failed = loop(i -> { throw new IllegalStateException(); }, r -> use(r.turn(), "v1", 0))
                .stoppingOnRepetition(2, reads).run("inspect", 3);
        assertEquals(TURN_LIMIT, failed.status());
        var repeatedId = loop(i -> "same", r -> use(Math.min(2, r.turn()), "v1", 0))
                .stoppingOnRepetition(2, reads).run("inspect", 3);
        assertEquals(DUPLICATE_CALL, repeatedId.status());
        assertEquals(2, repeatedId.observations().size());
    }
}
