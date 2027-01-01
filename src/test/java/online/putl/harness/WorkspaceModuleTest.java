package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.module.WorkspaceModule;
import online.putl.harness.resource.ResourceProvider;
import online.putl.harness.resource.WorkspaceBinding;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.TextEvidence;
import online.putl.harness.runtime.tool.ExecutionMode;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceModuleTest {
    private static final Tool.Spec READ = spec("read", "Read");
    private static final Tool.Call CALL = new Tool.Call("a", "read", Map.of());
    private static final Decision.Use USE = new Decision.Use(CALL);
    private static final Tool<Void> TOOL = Tool.of(READ, i -> true, i -> "value");
    private static final WorkspaceModule BINDING = w -> w.resource(String.class, c -> c.input(String.class));

    private static Harness harness(Workspace.Builder workspace) {
        return Harness.builder().workspace(workspace.build()).decisions(r -> fail("Unexpected model request")).build();
    }

    @Test void nestedInstallationIsImmediateButBindingAndInitializationArePerSession() {
        var log = new ArrayList<String>();
        WorkspaceModule a = w -> {
            log.add("declare");
            w.resource("first", c -> {
                var value = c.get(String.class);
                log.add(value);
                c.tool(Tool.of(READ, i -> true, i -> value));
            }, String.class);
        };
        WorkspaceModule b = w -> w.resource("second", c -> log.add("ready"));
        WorkspaceModule both = w -> w.install(a).install(b);
        for (boolean nested : List.of(false, true)) {
            log.clear();
            var w = Workspace.builder();
            if (nested) assertSame(w, w.install(both).install(BINDING));
            else w.install(BINDING).install(a).install(b);
            var built = Harness.builder().workspace(w.build()).decisions(r -> {
                assertEquals(List.of(READ), r.tools());
                return r.turn() == 1 ? USE : new Decision.Finish(r.observations().get(0).text());
            }).build();
            w.install(a);
            assertEquals(List.of("declare", "declare"), log);
            try (var one = built.conversation("one"); var two = built.conversation("two")) {
                assertEquals(List.of("declare", "declare", "one", "ready", "two", "ready"), log);
                assertEquals("one", one.prompt("read").result().message());
                assertEquals("two", two.prompt("read").result().message());
            }
        }
    }

    @Test void onlyIdentityOnTheCurrentInstallationPathIsCyclic() {
        var path = new WorkspaceModule[2];
        path[0] = w -> w.install(path[1]);
        path[1] = w -> w.install(path[0]);
        assertThrows(IllegalStateException.class, () -> Workspace.builder().install(path[0]));
        path[0] = w -> w.install(path[0]);
        assertThrows(IllegalStateException.class, () -> Workspace.builder().install(path[0]));
        assertThrows(NullPointerException.class, () -> Workspace.builder().install(null));
        var notifications = new AtomicInteger();
        class Module implements WorkspaceModule {
            final WorkspaceModule nested;
            Module(WorkspaceModule nested) { this.nested = nested; }
            @Override public void configure(Workspace.Builder w) {
                if (nested != null) w.install(nested);
                w.resource("same-name", c -> c.on(String.class, (role, s) -> notifications.incrementAndGet()));
            }
            @Override public boolean equals(Object other) { return other instanceof Module; }
            @Override public int hashCode() { return 0; }
        }
        var leaf = new Module(null);
        var workspace = Workspace.builder().install(new Module(leaf)).install(leaf)
                .resource("reader", c -> c.tool(Tool.of(READ, i -> true, i -> {
                    c.publish(i.role(), "event");
                    return "read";
                }))).build();
        var result = Harness.builder().workspace(workspace).decisions(thenFinish(USE, "ok")).build().run("read").result();
        assertEquals(COMPLETED, result.status());
        assertEquals(3, notifications.get());
    }

    @Test void staticAndDynamicCollisionsKeepTheirOriginalFailurePhase() {
        WorkspaceModule fixed = w -> w.tool(TOOL);
        WorkspaceModule provider = w -> w.provider("docs", b -> fail());
        WorkspaceModule dynamic = w -> w.resource("reader", c -> c.tool(TOOL));
        assertThrows(IllegalStateException.class, () -> Workspace.builder().install(fixed).install(fixed));
        assertThrows(IllegalStateException.class, () -> Workspace.builder().install(provider).install(provider));
        var declared = Workspace.builder().install(fixed).build();
        assertThrows(IllegalStateException.class, () -> Harness.builder().decisions(r -> fail()).workspace(declared)
                .tool(TOOL).build());
        for (var first : List.of(fixed, dynamic)) {
            var configured = harness(Workspace.builder().install(first).install(dynamic));
            assertThrows(IllegalStateException.class, configured::conversation);
        }
    }

    @Test void failedRegistrationAndInitializationReleaseOnlyOwnedResources() {
        var log = new ArrayList<String>();
        WorkspaceModule owned = w -> w.resource(Integer.class, c -> {
            c.own(() -> log.add("first"));
            c.own(() -> log.add("second"));
            return 1;
        });
        WorkspaceModule ready = w -> w.resource("reader", c -> log.add("ready"), Integer.class);
        WorkspaceModule missing = w -> w.resource("needs-text", c -> fail(), String.class);
        for (var error : List.of(missing, owned)) {
            var configured = harness(Workspace.builder().install(owned).install(ready).install(error));
            var failure = assertThrows(IllegalStateException.class, configured::conversation);
            if (error == missing) {
                assertTrue(failure.getMessage().contains("needs-text"));
                assertTrue(failure.getMessage().contains(String.class.getName()));
                assertEquals(List.of("second", "first"), log);
            } else assertEquals(List.of("second", "first", "second", "first"), log);
            log.clear();
        }
        AutoCloseable shared = () -> fail("Host owns this service");
        var broken = harness(Workspace.builder().install(owned).install(ready)
                .resource(AutoCloseable.class, c -> shared)
                .install(w -> w.resource("broken", c -> {
                    c.own(() -> { throw new IllegalStateException("close"); });
                    throw new IllegalArgumentException("init");
                })));
        var failure = assertThrows(IllegalArgumentException.class, broken::conversation);
        assertEquals("init", failure.getMessage());
        assertEquals("close", failure.getSuppressed()[0].getCause().getMessage());
        assertEquals(List.of("ready", "second", "first"), log);
    }

    @Test void communicationFactoriesRunBeforeInitializersEvenWhenDeclaredLast() {
        var approvals = new AtomicInteger();
        var channel = new Communication() {
            @Override public boolean approve(Tool.Invocation call) {
                approvals.incrementAndGet();
                return true;
            }
        };
        WorkspaceModule factory = w -> w.communication(c -> channel);
        WorkspaceModule late = w -> w.resource("late", c -> c.communication(channel));
        WorkspaceModule action = w -> w.resource("action", c ->
                c.tool(Tool.of(READ, c.communication()::approve, i -> "ok")));
        var delayed = Workspace.builder().install(action).install(late);
        for (var workspace : List.of(Workspace.builder().install(factory).install(action),
                Workspace.builder().install(action).install(factory), delayed)) {
            var result = Harness.builder().workspace(workspace.build())
                    .decisions(thenFinish(USE, "done")).build().run("test").result();
            assertEquals(workspace == delayed ? Observation.Status.DENIED : Observation.Status.SUCCESS,
                    result.observations().get(0).status());
            assertEquals(workspace == delayed ? 0 : 1, approvals.getAndSet(0));
            assertEquals(COMPLETED, result.status());
        }
        var conflict = harness(Workspace.builder().resource("should-not-run", c -> fail())
                .install(factory).install(factory));
        assertThrows(IllegalStateException.class, conflict::conversation);
    }

    @Test void anAllowingModuleCannotUndoAnotherModulesDenial() {
        WorkspaceModule allow = w -> w.resource("allow", c -> {
            c.guard(i -> true);
            c.authorizingRequests(r -> true);
        });
        WorkspaceModule guard = w -> w.resource("guard", c -> c.guard(i -> false));
        WorkspaceModule outbound = w -> w.resource("outbound", c -> c.authorizingRequests(r -> false));
        for (boolean first : List.of(true, false)) {
            for (var deny : List.of(guard, outbound)) {
                var workspace = Workspace.builder().install(first ? deny : allow).install(first ? allow : deny)
                        .tool(Tool.of(READ, i -> true, i -> fail("Denied handler"))).build();
                var decisions = new AtomicInteger();
                var result = Harness.builder().workspace(workspace).decisions(r -> {
                    decisions.incrementAndGet();
                    return r.turn() == 1 ? USE : new Decision.Finish("done");
                }).build().run("read").result();
                if (deny == guard) {
                    assertEquals(COMPLETED, result.status());
                    assertEquals(2, decisions.get());
                    assertEquals(Observation.Status.DENIED, result.observations().get(0).status());
                } else {
                    assertEquals(DENIED, result.status());
                    assertEquals(0, decisions.get());
                }
            }
        }
    }

    @Test void viewConflictsAreDetectedWhenSampled() {
        WorkspaceModule a = w -> w.resource("a", c -> c.contribute(v -> {
            v.location("a");
            v.instruction("rule", "a");
            v.fact("state", "a");
            v.target("read", "a");
        }));
        WorkspaceModule b = w -> w.resource("b", c -> c.contribute(v -> v.location("b")));
        var workspace = Workspace.builder().tool(TOOL).install(a).install(a).install(b).build();
        var result = Harness.builder().workspace(workspace).decisions(r -> new Decision.Finish(r.messages().stream()
                .filter(block -> block.source().equals("@location")).findFirst().orElseThrow().text()))
                .build().run("test").result();
        assertEquals("b", result.message());
        for (var conflict : List.<Consumer<WorkspaceView>>of(
                v -> v.instruction("rule", "b"), v -> v.fact("state", "b"), v -> v.target("read", "b"),
                v -> v.disable("missing"), v -> v.target("missing", "b"))) {
            var broken = harness(Workspace.builder().tool(TOOL).install(a)
                    .install(w -> w.resource("conflict", c -> c.contribute(conflict))));
            assertEquals(RUNTIME_FAILED, broken.run("test").result().status());
        }
        WorkspaceModule data = w -> w.resource("data", c -> c.data((view, role, task) ->
                List.of(ContextAssembler.Block.data("same", "body", 0, false))));
        assertEquals(RUNTIME_FAILED, harness(Workspace.builder().install(data).install(data)).run("test").result().status());
    }

    @Test void automaticEvidenceNotificationHappensAfterTheBatchEvenForSerialHandlers() {
        var log = new ArrayList<String>();
        var other = new Tool.Call("b", "other", Map.of());
        WorkspaceModule rules = w -> w.resource("rules", c -> {
            c.on(TextEvidence.class, (role, event) -> log.add("event"));
            c.contribute(v -> { if (log.contains("event")) v.disable("other"); });
        });
        var reader = Tool.of(READ, i -> true, (Tool.Reader) i -> {
            log.add("read");
            return new Observation.Output("a", List.of(new TextEvidence("doc", "v1", "text", 0, 1, 0)));
        });
        var second = Tool.of(spec("other", "Other"), i -> true, i -> {
            log.add("other");
            return "other";
        });
        var builder = Harness.builder().options(HarnessOptions.builder().tools(t -> t.maxCallsPerTurn(2)).build())
                .tool(second, ExecutionMode.SERIAL).decisions(thenFinish(Decision.batch(CALL, other), "ok"));
        var serial = Workspace.builder().install(rules).tool(reader, ExecutionMode.SERIAL).build();
        var single = Workspace.builder().install(rules).tool(reader).build();
        assertEquals(COMPLETED, builder.workspace(serial).build().run("read").result().status());
        assertEquals(List.of("read", "other", "event"), log);
        log.clear();
        assertEquals(REJECTED, builder.workspace(single).build().run("read").result().status());
        assertTrue(log.isEmpty());
        var split = builder.decisions(r -> switch (r.turn()) {
            case 1 -> new Decision.Use(CALL);
            case 2 -> new Decision.Use(other);
            default -> new Decision.Finish("ok");
        }).build().run("read").result();
        assertEquals(Observation.Status.DENIED, split.observations().get(1).status());
        assertEquals(List.of("read", "event"), log);
    }

    @Test void extractingLegacyDeclarationsKeepsProviderAndInputLifetimes() {
        var providers = new AtomicInteger();
        var closed = new ArrayList<String>();
        Function<WorkspaceBinding, ResourceProvider> factory = binding -> {
            providers.incrementAndGet();
            binding.own(() -> closed.add("provider"));
            return (access, ref) -> Optional.empty();
        };
        Consumer<WorkspaceContext> session = c -> {
            String text = c.get(String.class);
            c.own(() -> closed.add(text));
            c.contribute(v -> v.fact("text", text));
        };
        Workspace legacy = new Workspace() {
            public List<Tool<?>> tools() { return List.of(TOOL); }
            public Map<String, Function<WorkspaceBinding, ResourceProvider>> providers() {
                return Map.of("docs", factory);
            }
            public void prepare(WorkspaceContext c) {
                c.resource(String.class, c.input(String.class));
                c.resource("session", session, String.class);
            }
        };
        WorkspaceModule extracted = w -> w.provider("docs", factory).tool(TOOL).install(BINDING)
                .resource("session", session, String.class);
        for (var workspace : List.of(legacy, Workspace.builder().install(extracted).build())) {
            var h = Harness.builder().workspace(workspace).decisions(r -> {
                assertEquals(List.of(READ), r.tools());
                return new Decision.Finish(r.messages().stream().filter(b -> b.source().equals("@fact/text"))
                        .findFirst().orElseThrow().text());
            }).build();
            assertThrows(IllegalStateException.class, h::conversation);
            try (var space = h.openWorkspace("docs", "scope");
                 var a = space.conversation("A"); var b = space.conversation("B")) {
                assertEquals("A", a.prompt("test").result().message());
                assertEquals("B", b.prompt("test").result().message());
                assertEquals(1, providers.getAndSet(0));
                assertTrue(closed.isEmpty());
            }
            assertEquals(List.of("B", "A", "provider"), closed);
            closed.clear();
        }
    }
}
