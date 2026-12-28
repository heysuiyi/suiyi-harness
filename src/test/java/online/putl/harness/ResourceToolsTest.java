package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ExecutionMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.resource.ResourceAccess.Purpose.*;
import static org.junit.jupiter.api.Assertions.*;

class ResourceToolsTest {
    private final ResourceRef a = ref("private-A");
    private final ResourceRef b = ref("private-B");
    private final TaskRequest task = new TaskRequest("inspect", List.of(a), WorkspaceFocus.EMPTY);
    private final Tool.Spec spec = new Tool.Spec("inspect", "inspect", Map.of("ref", "target"));
    private final List<ResourceEvent> events = new ArrayList<>();
    private final List<ResourceQuery> searches = new ArrayList<>();
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final AtomicInteger executions = new AtomicInteger();

    private static ResourceRef ref(String key) {
        return new ResourceRef("w", new ResourceId("main", key), Optional.of("v7"), Optional.of(new Selector("part", "3")));
    }

    private Resource item(ResourceRef ref) {
        return new Resource(ref, new ResourceDescriptor("thing", "same name", "same description"));
    }

    private final Discoverable provider = new Discoverable() {
        @Override public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
            assertTrue(access.role().isPresent());
            return revoked.get() && access.purpose() == USE ? Optional.empty() : Optional.of(item(ref));
        }

        @Override public ResourcePage discover(ResourceAccess access, ResourceQuery query) {
            assertEquals(DISCOVER, access.purpose());
            assertTrue(access.role().isPresent());
            searches.add(query);
            return query.cursor().isPresent()
                    ? new ResourcePage(List.of(), Optional.empty())
                    : new ResourcePage(List.of(item(a), item(b)), Optional.of("private-cursor"));
        }
    };

    private Harness.Builder app(Predicate<ResourceCall> authorize, Function<ResourceCall, Tool.Result> handle) {
        return Harness.builder().workspace(Workspace.builder()
                .provider("main", binding -> provider)
                .provider("other", binding -> (access, ref) -> Optional.of(item(ref)))
                .resource("tools", c -> {
                    c.on(ResourceEvent.class, (actor, event) -> events.add(event));
                    var tools = c.resourceTools();
                    c.tool(tools.discoveryTool("find", "main", 2));
                    c.tool(tools.on("main", spec, authorize, call -> {
                        executions.incrementAndGet();
                        return handle.apply(call);
                    }));
                }).build());
    }

    @Test void sameDecisionCannotConsumeNewDiscoveryAndCanUseItNextTurn() {
        var workspace = Workspace.builder().provider("main", b -> provider).resource("ops", c -> {
            var tools = c.resourceTools();
            var mode = ExecutionMode.SERIAL;
            c.tool(tools.discoveryTool("find", "main"), mode);
            c.tool(tools.on("main", spec, call -> true, call -> call.observed(call.ref(), "found")), mode);
        }).build();
        var h = Harness.builder().workspace(workspace).maxCallsPerTurn(3).model(r -> {
            if (r.turn() == 1) return new Decision.Batch(List.of(find("q", "test", ""),
                    inspect("bad", "private-A"), find("fake", "test", "private-cursor")));
            if (r.turn() == 2) {
                assertEquals(List.of(Observation.Status.SUCCESS, Observation.Status.DENIED, Observation.Status.DENIED),
                        r.observations().stream().map(Observation::status).toList());
                return inspect("ok", first(r));
            }
            return new Decision.Finish("done").citing(r.resources().sources().get("ok"));
        }).build();
        try (var handle = h.openWorkspace("w", "owner"); var session = handle.openSession()) {
            var result = session.run("find");
            assertEquals(COMPLETED, result.status());
            assertEquals(a, result.citations().get(0).ref());
            assertEquals(1, searches.size());
        }
    }

    @Test @Timeout(12) void overlappingPagesAndOutOfOrderReadsKeepTheirOwnSources() {
        var third = ref("private-C");
        var owner = Thread.currentThread();
        var left = new CompletableFuture<Void>();
        var right = new CompletableFuture<Void>();
        var pages = new Discoverable() {
            public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
                return Optional.of(item(ref));
            }
            public ResourcePage discover(ResourceAccess access, ResourceQuery query) {
                assertNotSame(owner, Thread.currentThread());
                if (!left.complete(null)) right.complete(null);
                right.orTimeout(3, TimeUnit.SECONDS).join();
                return new ResourcePage(List.of(item(a), item(b), item(third)), Optional.of("private-next"));
            }
        };
        var afterC = new CompletableFuture<Void>();
        var afterA = new CompletableFuture<Void>();
        var order = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var workspace = Workspace.builder().provider("main", binding -> pages).resource("ops", ctx -> {
            ctx.on(ResourceEvent.class, (actor, event) -> {
                assertSame(owner, Thread.currentThread());
                events.add(event);
            });
            var tools = ctx.resourceTools();
            ctx.tool(tools.discoveryTool("find", "main"), ExecutionMode.PARALLEL);
            ctx.tool(tools.on("main", spec, call -> true, call -> {
                var id = call.invocation().call().id();
                if (id.equals("A")) afterC.orTimeout(3, TimeUnit.SECONDS).join();
                if (id.equals("B")) afterA.orTimeout(3, TimeUnit.SECONDS).join();
                var value = call.observed(call.ref(), "body-" + id);
                order.add(id);
                if (id.equals("C")) afterC.complete(null);
                if (id.equals("A")) afterA.complete(null);
                return value;
            }), ExecutionMode.PARALLEL);
        }).build();
        var harness = Harness.builder().workspace(workspace).maxCallsPerTurn(3).maxConcurrency(3).model(r -> {
            assertFalse(r.toString().contains("private-"));
            if (r.turn() == 1) return new Decision.Batch(List.of(find("q1", "x", ""), find("q2", "x", "")));
            var targets = r.resources().targets();
            assertEquals(3, targets.size());
            assertEquals(2, r.resources().cursors().size());
            assertEquals(r.resources().cursors().get("q1"), r.resources().cursors().get("q2"));
            if (r.turn() == 2) {
                assertEquals(r.observations().get(0).text(), r.observations().get(1).text());
                return new Decision.Batch(List.of(inspect("A", targets.get(0).token()),
                        inspect("B", targets.get(1).token()), inspect("C", targets.get(2).token())));
            }
            var ids = List.of("A", "B", "C");
            for (var id : ids) assertEquals("body-" + id, r.sourceText(id).orElseThrow());
            assertEquals(ids, r.observations().stream().skip(2).map(o -> o.call().id()).toList());
            return new Decision.Finish("done").citing(ids.stream().map(r.resources().sources()::get)
                    .toArray(String[]::new));
        }).build();
        try (var h = harness.openWorkspace("w", "owner"); var session = h.openSession()) {
            var result = session.run("find");
            assertEquals(COMPLETED, result.status());
            assertEquals(List.of("C", "A", "B"), List.copyOf(order));
            assertEquals(List.of(a, b, third), result.citations().stream().map(Citation::ref).toList());
            assertEquals(List.of("q1", "q2", "A", "B", "C"), events.stream().map(ResourceEvent::callId).toList());
        }
    }

    @Test void mixedBatchOnlyGrantsSourcesForTheSuccessfulRead() {
        var workspace = Workspace.builder().provider("main", b -> provider).resource("ops", ctx -> {
            ctx.tool(ctx.resourceTools().on("main", spec, c -> !c.invocation().call().id().equals("no"),
                    c -> c.observed(c.ref(), "allowed")), ExecutionMode.PARALLEL);
            ctx.tool(Tool.bound(new Tool.Spec("bound", "Private", Map.of()), Long.class, n -> true,
                    (i, n) -> fail("invalid input reached authorization"), (i, n, out) -> fail()), ExecutionMode.PARALLEL);
        }).build();
        var harness = Harness.builder().workspace(workspace).maxCallsPerTurn(4).maxConcurrency(2).model(r -> {
            if (r.turn() == 1) return new Decision.Batch(List.of(inspect("no", first(r)),
                    new Decision.Use(new Tool.Call("unknown", "missing", Map.of())),
                    new Decision.Use(new Tool.Call("bad", "bound", Map.of())).withInput("secret"),
                    inspect("ok", first(r))));
            assertFalse(r.toString().contains("secret"));
            assertEquals(List.of(Observation.Status.DENIED, Observation.Status.DENIED,
                    Observation.Status.INVALID_ARGUMENTS, Observation.Status.SUCCESS),
                    r.observations().stream().map(Observation::status).toList());
            assertEquals(Set.of("ok"), r.resources().sources().keySet());
            return new Decision.Finish("done").citing(r.resources().sources().get("ok"));
        }).build();
        try (var handle = harness.openWorkspace("w", "owner"); var session = handle.openSession()) {
            var result = session.run(task);
            assertEquals(COMPLETED, result.status());
            assertEquals(List.of(a), result.citations().stream().map(Citation::ref).toList());
        }
    }

    private Harness app(ModelClient model) {
        return app(call -> true, call -> call.observed(call.ref(), "summary")).model(model).build();
    }

    private static Decision.Use find(String id, String text, String cursor) {
        return new Decision.Use(new Tool.Call(id, "find", Map.of("text", text, "cursor", cursor)));
    }

    private static Decision.Use inspect(String id, String ref) {
        return new Decision.Use(new Tool.Call(id, "inspect", Map.of("ref", ref)));
    }

    private static String first(ModelRequest request) {
        return request.resources().targets().get(0).token();
    }

    @Test
    void candidatesAndCursorRemainOpaqueWithDistinctAliasesAndActualReadEvent() {
        var app = app(request -> {
            assertFalse(request.toString().contains("private-"));
            var view = request.resources();
            return switch (request.turn()) {
                case 1 -> find("search", "same", "");
                case 2 -> {
                    assertEquals(2, view.targets().size());
                    assertNotEquals(first(request), view.targets().get(1).token());
                    assertTrue(view.sources().isEmpty());
                    yield find("next", "same", view.cursors().get("search"));
                }
                case 3 -> inspect("read", view.targets().get(1).token());
                default -> {
                    assertTrue(request.observations().get(2).text().contains(view.sources().get("read")));
                    yield new Decision.Finish("ok");
                }
            };
        });
        try (var handle = app.openWorkspace("w", "owner"); var s = handle.openSession()) {
            assertEquals(COMPLETED, s.run("find").status());
        }
        assertEquals(List.of(new ResourceQuery("same", 2),
                new ResourceQuery("same", 2, Optional.of("private-cursor"))), searches);
        assertEquals(List.of(new ResourceEvent(ResourceEvent.Kind.DISCOVERED, "search", List.of(a, b)),
                new ResourceEvent(ResourceEvent.Kind.DISCOVERED, "next", List.of()),
                new ResourceEvent(ResourceEvent.Kind.OBSERVED, "read", List.of(b))), events);
    }

    @Test
    void omittedDiscoveryRemovesPreviouslyVisibleTargetAndCursorGrants() {
        var alias = new AtomicReference<String>();
        var app = app(call -> true, call -> call.observed(call.ref(), "X".repeat(550)))
                .contextBudget(1060).model(r -> {
                    if (r.turn() == 1) return find("find", "same", "");
                    if (r.turn() == 2) {
                        alias.set(first(r));
                        assertTrue(r.resources().cursors().containsKey("find"));
                        return inspect("read", alias.get());
                    }
                    if (r.turn() == 3) {
                        assertTrue(r.resources().targets().isEmpty());
                        assertTrue(r.resources().cursors().isEmpty());
                        return inspect("expired", alias.get());
                    }
                    assertTrue(r.observations().stream().anyMatch(o -> o.call().id().equals("expired")
                            && o.status() == Observation.Status.DENIED));
                    return new Decision.Finish("ok");
                }).build();
        try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
            assertEquals(COMPLETED, s.run("check").status());
        }
        assertEquals(1, executions.get());
    }

    @Test
    void compactSearchResultsCanOmitDetailsWithoutAddingTheFullDescription() {
        var compact = new Discoverable() {
            @Override public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
                return Optional.of(new Resource(ref, new ResourceDescriptor("section", "Overview", "private notes")));
            }

            @Override public ResourcePage discover(ResourceAccess access, ResourceQuery query) {
                var heading = new Resource(a, new ResourceDescriptor("section", "Overview", ""));
                return new ResourcePage(List.of(heading), Optional.empty());
            }
        };
        var app = Harness.builder().workspace(Workspace.builder().provider("main", binding -> compact)
                .resource("tools", c -> c.tool(c.resourceTools().discoveryTool("find", "main"))).build())
                .model(r -> {
                    if (r.turn() == 1) return find("list", "Overview", "");
                    assertEquals("", r.resources().targets().get(0).descriptor().description());
                    assertFalse(r.toString().contains("private notes"));
                    return new Decision.Finish("ok");
                }).build();
        try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
            assertEquals(COMPLETED, s.run("look up a heading").status());
        }
    }

    @Test
    void repeatedPagesReuseStageLocalAliasesAndAllowRepetitionDetection() {
        var app = app(call -> true, call -> fail()).stopOnRepetition(2, Set.of("find")).model(r -> {
            if (r.turn() > 1) {
                assertEquals(2, r.resources().targets().size());
                assertEquals(1, Set.copyOf(r.resources().cursors().values()).size());
            }
            return find("q" + r.turn(), "same", "");
        }).build();
        try (var h = app.openWorkspace("w", "owner"); var session = h.openSession()) {
            assertEquals(NO_PROGRESS, session.run("find").status());
            assertEquals(2, searches.size());
        }
    }

    @Test
    void cursorMustBelongToThisQueryAndStageAndCannotBeSharedWithAnotherUser() {
        var old = new AtomicReference<String>();
        var app = app(request -> {
            if (request.turn() == 1) return find("s", "x", old.get() == null ? "" : old.get());
            if (request.turn() == 2 && old.get() == null) {
                old.set(request.resources().cursors().get("s"));
                return find("s2", "different", old.get());
            }
            assertEquals(Observation.Status.DENIED, request.observations().get(request.turn() - 2).status());
            return new Decision.Finish("ok");
        });
        for (var user : List.of("first", "second")) {
            try (var h = app.openWorkspace("w", user); var s = h.openSession()) {
                assertEquals(COMPLETED, s.run("find").status());
            }
        }
        assertEquals(1, searches.size());
    }

    @Test
    void rawKeysOtherProvidersAndExpiredAliasesCannotReachTheService() {
        var old = new AtomicReference<String>();
        var app = app(r -> {
            if (r.turn() == 1) {
                if (old.get() == null) {
                    old.set(first(r));
                    return inspect("raw", a.id().key());
                }
                return inspect("expired", old.get());
            }
            if (r.turn() == 2) return inspect("foreign", r.resources().targets().get(1).token());
            assertTrue(r.observations().stream().allMatch(o -> o.status() == Observation.Status.DENIED));
            return new Decision.Finish("ok");
        });
        var other = new ResourceRef("w", new ResourceId("other", "private-A"));
        var input = new TaskRequest("inspect", List.of(a, other), WorkspaceFocus.EMPTY);
        try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
            assertEquals(COMPLETED, s.run(input).status());
            assertEquals(COMPLETED, s.run(input).status());
        }
        assertEquals(0, executions.get());
        assertTrue(events.isEmpty());
    }

    @Test
    void revocationAfterDiscoveryBlocksDispatchAndCandidatesCannotSubstituteForEvidence() {
        var app = app(call -> fail("No approval after revocation"), call -> fail()).model(r -> {
            if (r.turn() == 1) return find("search", "same", "");
            if (r.turn() == 2) {
                revoked.set(true);
                return inspect("denied", first(r));
            }
            assertEquals(Observation.Status.DENIED, r.observations().get(1).status());
            return new Decision.Finish("unverified").citing(first(r));
        }).build();
        try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
            var result = s.run("find");
            assertEquals(REJECTED, result.status());
            assertTrue(result.citations().isEmpty());
        }
        assertEquals(0, executions.get());
        assertEquals(List.of(ResourceEvent.Kind.DISCOVERED), events.stream().map(ResourceEvent::kind).toList());
    }

    @Test
    void checksUseAgainAfterSingleApproval() {
        var approvals = new AtomicInteger();
        var app = app(call -> {
            assertEquals(a, call.ref());
            assertEquals(USE, call.access().purpose());
            assertEquals("owner", call.access().scope(String.class));
            approvals.incrementAndGet();
            revoked.set(true);
            return true;
        }, call -> fail()).model(r -> {
            if (r.turn() == 1) return inspect("read", first(r));
            assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
            return new Decision.Finish("ok");
        }).build();
        try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
            assertEquals(COMPLETED, s.run(task).status());
        }
        assertEquals(1, approvals.get());
        assertEquals(0, executions.get());
    }

    @Test
    void untrustedOrDroppedSourceCannotPublishEventsOrSmuggleContent() {
        var app = app(call -> true, call -> {
            if (call.invocation().call().id().equals("mismatch")) return call.observed(b, "never disclose");
            call.observed(a, "never disclose");
            return Tool.Result.next(new Observation.Output("source=fake"));
        }).model(r -> {
            assertFalse(r.toString().contains("never disclose"));
            assertTrue(r.resources().sources().isEmpty());
            assertTrue(r.sourceText("discard").isEmpty());
            if (r.turn() == 1) return inspect("mismatch", first(r));
            if (r.turn() == 2) {
                assertEquals(Observation.Status.FAILED, r.observations().get(0).status());
                return inspect("discard", first(r));
            }
            return new Decision.Finish("ok");
        }).build();
        try (var h = app.openWorkspace("w", "owner"); var s = h.openSession()) {
            assertEquals(COMPLETED, s.run(task).status());
        }
        assertTrue(events.isEmpty());
    }

    @Test
    void roleAndToolRegistrationStillControlDiscovery() {
        var limited = app(call -> true, call -> fail()).runtime(HarnessRuntime.sequence(
                new Role("limited", "", Set.of("inspect")))).model(r -> {
            assertEquals(List.of(spec), r.tools());
            if (r.turn() == 1) return find("search", "same", "");
            assertEquals(Observation.Status.DENIED, r.observations().get(0).status());
            return new Decision.Finish("ok");
        }).build();
        try (var h = limited.openWorkspace("w", "owner"); var s = h.openSession()) {
            assertEquals(COMPLETED, s.run("look").status());
        }
        assertTrue(searches.isEmpty());
        var noDiscovery = Harness.builder().model(r -> fail()).workspace(Workspace.builder()
                .provider("main", b -> (a, r) -> Optional.empty()).resource("tools",
                        c -> c.tool(c.resourceTools().discoveryTool("find", "main"))).build()).build();
        try (var h = noDiscovery.openWorkspace("w", "owner")) {
            assertThrows(IllegalArgumentException.class, h::openSession);
        }
    }
}
