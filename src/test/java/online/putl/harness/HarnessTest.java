package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class HarnessTest {
    private static final Tool.Spec READ = spec("read", "Read the current item");
    private static final Tool<Void> TOOL = Tool.of(READ, i -> true, i -> "article");
    private static final Decision.Use USE = useTool("1", "read");
    private static final DecisionSource READER = request -> {
        if (request.turn() == 1) {
            assertEquals(List.of(READ), request.tools());
            assertTrue(request.observations().isEmpty());
            return USE;
        }
        return new Decision.Finish(request.observations().get(0).text());
    };

    @Test void simpleTaskOnlyPaysForTheTaskAndTheTurnCounter() {
        var harness = Harness.builder().contextBudget("Hi".length() + "turn=1/16".length()).decisions(request -> {
            assertEquals(List.of("task", "@turn"), request.messages().stream().map(ContextAssembler.Block::source).toList());
            assertEquals(List.of("Hi", "turn=1/16"), request.messages().stream().map(ContextAssembler.Block::text).toList());
            return new Decision.Finish("ok");
        }).build();
        assertEquals(COMPLETED, harness.run("Hi").result().status());
    }

    @Test void oneShotWorksWithOnlyAModelOrAnExistingTool() {
        var assistant = Harness.builder().decisions(request -> {
            assertTrue(request.tools().isEmpty());
            assertTrue(request.messages().stream().anyMatch(b -> b.source().equals("task") && b.text().equals("你好")));
            return new Decision.Finish("你好！");
        }).build();
        assertEquals("你好！", assistant.run("你好").result().message());
        var reader = Harness.builder().decisions(READER).tool(TOOL).build();
        assertEquals("article", reader.run("summarize").result().message());
        assertThrows(IllegalStateException.class, () -> Harness.builder().build());
    }

    @Test void knownDuplicatesFailAtRegistrationOrCompositionAndDynamicOnesAtOpen() {
        assertThrows(IllegalStateException.class, () -> Harness.builder().tool(TOOL).tool(TOOL));
        assertThrows(IllegalStateException.class, () -> Workspace.builder().tool(TOOL).tool(TOOL));
        var workspace = Workspace.builder().tool(TOOL).build();
        var common = Harness.builder().decisions(r -> fail()).tool(TOOL);
        assertThrows(IllegalStateException.class, () -> common.workspace(workspace).build());
        var closed = new AtomicInteger();
        var dynamic = common.workspace(c -> {
            c.own(closed::incrementAndGet);
            c.tool(TOOL);
        }).build();
        var error = assertThrows(IllegalStateException.class, dynamic::conversation);
        assertTrue(error.getMessage().contains("read"));
        assertEquals(1, closed.get());
    }

    @Test void validatesAllRequirementsBeforeInitializingAndReleasesOnlyOwnedResources() {
        var closed = new ArrayList<String>();
        AutoCloseable shared = () -> closed.add("shared");
        Workspace broken = c -> {
            c.resource(AutoCloseable.class, shared);
            c.own(() -> closed.add("first"));
            c.own(() -> closed.add("second"));
            c.resource("ready", ignored -> fail("No initialization on missing dependencies"));
            c.resource("rules", ignored -> fail(), Path.class);
        };
        var harness = Harness.builder().workspace(broken).decisions(r -> fail()).build();
        var failure = assertThrows(IllegalStateException.class, harness::conversation);
        assertTrue(failure.getMessage().contains("rules"));
        assertTrue(failure.getMessage().contains("Path"));
        assertEquals(List.of("second", "first"), closed);
        var ambiguous = Workspace.builder().resource(String.class, c -> "A").resource(String.class, c -> "B").build();
        assertThrows(IllegalStateException.class, () -> Harness.builder().workspace(ambiguous).decisions(r -> fail()).build().conversation());
    }

    @Test void independentProjectsReadIdenticallyNamedFilesConcurrently(@TempDir Path root) throws Exception {
        var bothReading = new CyclicBarrier(2);
        var workspace = Workspace.builder()
                .resource("reader", c -> {
                    Path project = c.get(Path.class);
                    c.tool(Tool.of(READ, i -> true, i -> {
                        bothReading.await(5, TimeUnit.SECONDS);
                        return Files.readString(project.resolve("README.md"));
                    }));
                }, Path.class)
                .resource(Path.class, c -> c.input(Path.class))
                .build();
        var harness = Harness.builder().decisions(READER).workspace(workspace).build();
        var a = Files.createDirectory(root.resolve("a"));
        var b = Files.createDirectory(root.resolve("b"));
        Files.writeString(a.resolve("README.md"), "project A");
        Files.writeString(b.resolve("README.md"), "project B");

        var pool = Executors.newFixedThreadPool(2);
        try (var first = harness.conversation(a); var second = harness.conversation(b)) {
            var left = pool.submit(() -> first.prompt("read").result());
            var right = pool.submit(() -> second.prompt("read").result());
            assertEquals("project A", left.get(10, TimeUnit.SECONDS).message());
            assertEquals("project B", right.get(10, TimeUnit.SECONDS).message());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void bindingIsDeferredUntilOpenAndCanUseAnAddressOtherThanAFile() {
        var calls = new AtomicInteger();
        var closed = new AtomicInteger();
        var retained = new AtomicReference<WorkspaceContext>();
        Workspace workspace = c -> {
            retained.set(c);
            var address = c.input(0, String.class) + "/" + c.input(1, String.class);
            var articles = Map.of("user/42", "draft");
            c.own(closed::incrementAndGet);
            c.tool(Tool.of(READ, i -> articles.containsKey(address), i -> articles.get(address)));
        };
        var harness = Harness.builder().workspace(workspace).decisions(r -> {
            calls.incrementAndGet();
            return READER.decide(r);
        }).build();
        var session = harness.conversation("user", "42");
        assertEquals(0, calls.get());
        assertThrows(IllegalStateException.class, () -> retained.get().tool(TOOL));
        assertEquals("draft", session.prompt("first").result().message());
        assertEquals("draft", session.prompt("second").result().message());
        session.close();
        session.close();
        assertEquals(1, closed.get());
        assertThrows(IllegalStateException.class, () -> session.prompt("closed").result());
        assertEquals(4, calls.get());
    }

    @Test void oneShotClosesOnFailureAndPreservesClarificationAndBudgetStops() {
        var closed = new AtomicInteger();
        Workspace workspace = c -> c.own(closed::incrementAndGet);
        var builder = Harness.builder().workspace(workspace);
        var failed = builder.decisions(r -> { throw new IllegalStateException(); }).build();
        assertEquals(MODEL_FAILED, failed.run("first").result().status());
        var ask = builder.decisions(r -> new Decision.Ask("Which article?")).build();
        assertEquals(NEEDS_INPUT, ask.run("second").result().status());
        var tiny = builder.contextBudget(1).decisions(r -> fail()).build();
        assertEquals(CONTEXT_LIMIT, tiny.run("third").result().status());
        assertEquals(3, closed.get());
    }

    @Test void failedInitializationKeepsTheOriginalFailureAndClosesAllOwnedServices() {
        var closed = new AtomicInteger();
        Workspace workspace = c -> c.resource("factory", context -> {
            context.own(closed::incrementAndGet);
            context.own(() -> { throw new IllegalStateException("cleanup"); });
            throw new IllegalArgumentException("init");
        });
        var harness = Harness.builder().decisions(r -> fail()).workspace(workspace).build();
        var error = assertThrows(IllegalArgumentException.class, harness::conversation);
        assertEquals("init", error.getMessage());
        assertEquals(1, error.getSuppressed().length);
        assertEquals(1, closed.get());
    }

    @Test void concurrentUseIsRejectedWithoutBlockingTheHostChannel() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var harness = Harness.builder().decisions(r -> {
            started.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return fail(stop);
            }
            return new Decision.Finish("ok");
        }).build();
        var pool = Executors.newSingleThreadExecutor();
        try (var session = harness.conversation()) {
            var first = pool.submit(() -> session.prompt("first").result());
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> session.prompt("busy").result());
                assertThrows(IllegalStateException.class, session::close);
            } finally {
                release.countDown();
            }
            assertEquals(COMPLETED, first.get(5, TimeUnit.SECONDS).status());
        } finally {
            pool.shutdownNow();
        }
    }
}
