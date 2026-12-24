package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.resource.ResourceAccess.Purpose.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceResourceFlowTest {
    private final ResourceRef a = new ResourceRef("w", new ResourceId("main", "a"));
    private final ResourceRef b = new ResourceRef("w", new ResourceId("main", "b"));
    private final Tool.Spec inspect = new Tool.Spec("inspect", "Read value", Map.of("ref", "target"));
    private final ResourceProvider provider = (access, ref) -> Optional.of(new Resource(ref,
            new ResourceDescriptor(ref.equals(a) ? "flag" : "counter", ref.id().key(), "")));

    private TaskRequest request(ResourceRef chosen) {
        return new TaskRequest("check", List.of(chosen), new WorkspaceFocus(Optional.of(b), List.of(b), List.of()));
    }

    private static Decision act(ModelRequest request) {
        if (request.turn() == 1) return new Decision.Use(new Tool.Call("read", "inspect",
                Map.of("ref", request.resources().targets().get(0).token())));
        return new Decision.Finish("ok").citing(request.resources().sources().get("read"));
    }

    @Test
    void parallelSessionsHaveIndependentTargetsEventsAndChannelsWithoutSearchTextOrVersions() throws Exception {
        var barrier = new CyclicBarrier(2);
        var overlap = new AtomicBoolean(true);
        class Channel implements Communication {
            final List<ResourceRef> observed = new ArrayList<>();
        }
        var left = new Channel();
        var right = new Channel();
        var app = Harness.builder().model(WorkspaceResourceFlowTest::act).workspace(Workspace.builder()
                .provider("main", binding -> provider).resource("ops", c -> {
                    var channel = c.input(Channel.class);
                    c.communication(channel);
                    c.on(ResourceEvent.class, (role, event) -> channel.observed.addAll(event.refs()));
                    c.tool(c.resourceTools().on("main", inspect, call -> true, call -> {
                        if (overlap.get()) {
                            try { barrier.await(5, SECONDS); }
                            catch (Exception e) { throw new AssertionError(e); }
                        }
                        var value = call.ref().equals(a) ? Boolean.TRUE : Integer.valueOf(42);
                        return call.observed(call.ref(), value.toString());
                    }));
                }).build()).build();
        try (var h = app.openWorkspace("w", "owner"); var second = h.openSession(right)) {
            try (var first = h.openSession(left)) {
                var running = new FutureTask<>(() -> first.run(request(a)));
                new Thread(running).start();
                var other = second.run(request(b));
                assertEquals(List.of(new Citation(a, "inspect")), running.get(5, SECONDS).citations());
                assertEquals(List.of(new Citation(b, "inspect")), other.citations());
            }
            overlap.set(false);
            assertEquals(COMPLETED, second.run(request(b)).status());
        }
        assertEquals(List.of(a), left.observed);
        assertEquals(List.of(b, b), right.observed);
    }

    @Test
    void providerCannotBroadenTheSelectionOrSubstituteAnotherWorkspace() {
        var part = new ResourceRef("w", a.id(), Optional.empty(), Optional.of(new Selector("part", "3")));
        var foreign = new ResourceRef("different", a.id(), Optional.empty(), part.selector());
        for (var substituted : List.of(a, foreign)) {
            var app = Harness.builder().model(r -> fail("Invalid target reached the model"))
                    .workspace(Workspace.builder().provider("main", binding ->
                            (actor, ref) -> provider.resolve(actor, substituted)).build()).build();
            try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
                var result = s.run(request(part));
                assertEquals(substituted == a ? CONFLICT : DENIED, result.status());
                assertTrue(result.trace().isEmpty());
            }
        }
    }

    @Test
    void submissionRemainsFixedAcrossUiChangesButALiveTargetRejectsSwitchDuringApproval() {
        for (boolean live : List.of(false, true)) {
            var active = new AtomicReference<>(a);
            var executed = new AtomicReference<ResourceRef>();
            var app = Harness.builder().workspace(Workspace.builder().provider("main", binding -> provider)
                    .resource("ops", c -> {
                        if (live) c.contribute(view -> view.target("inspect", active.get().id().key()));
                        c.tool(c.resourceTools().on("main", inspect, call -> {
                            assertEquals(a, call.ref());
                            if (live) active.set(b);
                            return true;
                        }, call -> {
                            executed.set(call.ref());
                            return call.observed(call.ref(), "done");
                        }));
                    }).build()).model(r -> {
                        if (!live) active.set(new ResourceRef("w", new ResourceId("main", "c")));
                        if (r.turn() == 2 && live) {
                            assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
                            return new Decision.Ask("Confirm the new selection");
                        }
                        return act(r);
                    }).build();
            try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
                assertEquals(live ? NEEDS_INPUT : COMPLETED, s.run(request(a)).status());
                assertEquals(live ? null : a, executed.get());
            }
        }
    }

    @Test
    void reopensByIdentityAndNeverSilentlyFollowsANewerVersion() {
        var name = new AtomicReference<>("original");
        var version = new AtomicReference<>("v1");
        var allowed = new AtomicBoolean(true);
        var app = Harness.builder().model(WorkspaceResourceFlowTest::act).workspace(Workspace.builder()
                .provider("main", binding -> (access, ref) -> {
                    if (!allowed.get()) return Optional.empty();
                    var actual = new ResourceRef("w", a.id(), Optional.of(version.get()), Optional.empty());
                    return Optional.of(new Resource(actual, new ResourceDescriptor("type", name.get(), "")));
                }).resource("ops", c -> c.tool(c.resourceTools().on("main", inspect, call -> true,
                        call -> call.observed(call.ref(), "ok")))).build()).build();
        try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
            var cited = s.run(request(a)).citations().get(0).ref();
            assertEquals(Optional.of("v1"), cited.revision());
            name.set("renamed");
            assertEquals("renamed", h.resources().resolve(cited).orElseThrow().descriptor().name());
            version.set("v2");
            assertThrows(ResourceConflictException.class, () -> h.resources().resolve(cited));
            assertEquals(CONFLICT, s.run(request(cited)).status());
            allowed.set(false);
            assertTrue(h.resources().resolve(cited).isEmpty());
        }
    }

    @Test
    void revocationAfterObservationStopsBeforeEvenOneMoreModelInvocation() {
        var allowed = new AtomicBoolean(true);
        var calls = new AtomicInteger();
        var app = Harness.builder().model(r -> {
            calls.incrementAndGet();
            return act(r);
        }).workspace(Workspace.builder()
                .provider("main", binding -> (access, ref) -> access.purpose() == SEND && !allowed.get()
                        ? Optional.empty() : provider.resolve(access, ref))
                .resource("ops", c -> {
                    c.on(ResourceEvent.class, (role, event) -> allowed.set(false));
                    c.tool(c.resourceTools().on("main", inspect, call -> true, call -> call.observed(call.ref(), "data")));
                }).build()).build();
        try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
            var result = s.run(request(a));
            assertEquals(DENIED, result.status());
            assertEquals(1, calls.get());
            assertTrue(result.citations().isEmpty());
        }
    }
}
