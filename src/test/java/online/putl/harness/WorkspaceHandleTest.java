package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.resource.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static online.putl.harness.core.RunResult.Status.COMPLETED;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceHandleTest {
    private final ResourceRef ref = new ResourceRef("w", new ResourceId("main", "42"));
    private final Resource resource = new Resource(ref, new ResourceDescriptor("kind", "visible", ""));
    private final ResourceQuery query = new ResourceQuery("", 1);

    private Harness harness(Workspace workspace) {
        return Harness.builder().workspace(workspace).decisions(r -> fail("Unexpected model call")).build();
    }

    @Test
    void uiBrowsingNeedsNoModelOrSessionAndNeverFallsBackToAnotherNamespace() {
        var resolutions = new AtomicInteger();
        Discoverable provider = new Discoverable() {
            @Override public Optional<Resource> resolve(ResourceAccess access, ResourceRef requested) {
                assertEquals("owner", access.scope(String.class));
                assertEquals("w", access.workspaceId());
                assertEquals(ResourceAccess.Purpose.DESCRIBE, access.purpose());
                assertTrue(access.role().isEmpty());
                resolutions.incrementAndGet();
                return Optional.of(resource);
            }

            @Override public ResourcePage discover(ResourceAccess access, ResourceQuery request) {
                assertEquals(ResourceAccess.Purpose.DISCOVER, access.purpose());
                assertTrue(access.role().isEmpty());
                return new ResourcePage(List.of(resource), Optional.of("next"));
            }
        };
        var builder = Workspace.builder().provider("main", b -> provider);
        assertThrows(IllegalStateException.class, () -> builder.provider("main", b -> provider));
        var app = harness(builder.build());
        assertThrows(IllegalStateException.class, app::conversation);
        var handle = app.openWorkspace("w", "owner");
        var ui = handle.resources();
        assertEquals(resource, ui.discover("main", query).items().get(0));
        assertEquals(resource, ui.resolve(ref).orElseThrow());
        assertTrue(ui.resolve(new ResourceRef("elsewhere", ref.id())).isEmpty());
        assertTrue(ui.resolve(new ResourceRef("w", new ResourceId("other", "42"))).isEmpty());
        assertEquals(1, resolutions.get());
        handle.close();
        assertThrows(IllegalStateException.class, () -> ui.resolve(ref));
        assertThrows(IllegalStateException.class, handle::conversation);
        assertThrows(IllegalStateException.class, handle::resources);
    }

    @Test
    void factoryOncePerHandleWithSeparateLifetimesForOverlappingSessions() {
        var log = new ArrayList<String>();
        var app = Harness.builder().workspace(Workspace.builder().provider("main", binding -> {
            log.add(binding.provider() + binding.workspaceId() + binding.scope(String.class));
            binding.own(() -> log.add("provider"));
            return (access, r) -> Optional.of(resource);
        }).resource("session", c -> {
            var label = c.input(String.class);
            c.own(() -> log.add(label));
            c.contribute(v -> v.fact("label", label));
        }).build()).decisions(r -> new Decision.Finish(r.messages().stream()
                .filter(b -> b.source().equals("@fact/label")).findFirst().orElseThrow().text())).build();
        var handle = app.openWorkspace("w", "owner");
        var a = handle.conversation("A");
        var b = handle.conversation("B");
        assertEquals("A", a.prompt("first").result().message());
        assertEquals("B", b.prompt("second").result().message());
        a.close();
        a.close();
        assertThrows(IllegalStateException.class, handle::close);
        assertEquals(COMPLETED, b.prompt("third").result().status());
        b.close();
        assertEquals(List.of("mainwowner", "A", "B"), log);
        handle.close();
        handle.close();
        assertEquals(List.of("mainwowner", "A", "B", "provider"), log);
    }

    @Test
    void failedFactoryAndFailedSessionOpenReleaseExactlyTheirOwnedResources() {
        var log = new ArrayList<String>();
        var builder = Workspace.builder().provider("main", b -> {
            b.own(() -> log.add("first"));
            return (a, r) -> Optional.empty();
        });
        var first = builder.resource("broken", c -> {
            c.own(() -> log.add("session"));
            throw new IllegalStateException();
        }).build();
        var broken = builder.provider("second", b -> {
            b.own(() -> log.add("second"));
            throw new IllegalArgumentException();
        }).build();
        assertThrows(IllegalArgumentException.class, () -> harness(broken).openWorkspace("w", "owner"));
        assertEquals(List.of("second", "first"), log);
        try (var h = harness(first).openWorkspace("w", "owner")) {
            assertThrows(IllegalStateException.class, h::conversation);
            assertEquals("session", log.get(2));
        }
        assertEquals(List.of("second", "first", "session", "first"), log);
    }

    @Test
    void closingDuringUiAccessFailsImmediatelyWithoutPoisoningTheHandle() throws Exception {
        var entered = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var app = harness(Workspace.builder().provider("main", b -> (actor, requested) -> {
            entered.countDown();
            try { assertTrue(done.await(5, SECONDS)); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
            return Optional.of(resource);
        }).build());
        try (var handle = app.openWorkspace("w", "owner")) {
            var read = new FutureTask<>(() -> handle.resources().resolve(ref));
            new Thread(read).start();
            try {
                assertTrue(entered.await(5, SECONDS));
                assertThrows(IllegalStateException.class, handle::close);
            } finally {
                done.countDown();
            }
            assertEquals(Optional.of(resource), read.get(5, SECONDS));
        }
    }

    @Test
    void rejectsOversizedCrossProviderAndDuplicatePagesAndStaleResolutions() {
        var foreign = new Resource(new ResourceRef("w", new ResourceId("other", "42")), resource.descriptor());
        Discoverable provider = new Discoverable() {
            @Override public Optional<Resource> resolve(ResourceAccess a, ResourceRef r) { return Optional.of(resource); }

            @Override public ResourcePage discover(ResourceAccess access, ResourceQuery request) {
                return new ResourcePage(request.text().isEmpty() ? List.of(resource, resource) : List.of(foreign),
                        Optional.empty());
            }
        };
        try (var handle = harness(Workspace.builder().provider("main", b -> provider).build())
                .openWorkspace("w", "user")) {
            var ui = handle.resources();
            assertThrows(IllegalStateException.class, () -> ui.discover("main", query));
            assertThrows(IllegalStateException.class, () -> ui.discover("main", new ResourceQuery("", 2)));
            assertThrows(IllegalStateException.class, () -> ui.discover("main", new ResourceQuery("foreign", 1)));
            assertThrows(ResourceConflictException.class, () -> ui.resolve(new ResourceRef("w", ref.id(),
                    Optional.of("old"), Optional.empty())));
        }
    }
}
