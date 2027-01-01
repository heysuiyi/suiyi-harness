package online.putl.harness.model;

import online.putl.harness.call.Call;
import online.putl.harness.model.content.*;
import online.putl.harness.model.event.ModelEvent;
import online.putl.harness.model.event.ModelEvent.*;
import online.putl.harness.model.message.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static online.putl.harness.model.message.StopReason.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class ModelClientTest {
    @Test void adapterCancellationStopsAllRegisteredWork() {
        for (var cause : List.of(new InterruptedException(), new CancellationException())) {
            var events = new ArrayList<ModelEvent>();
            var releases = new AtomicInteger();
            var port = new AtomicReference<ModelOutput>();
            var call = ModelClient.of((request, output) -> {
                port.set(output);
                output.onCancel(releases::incrementAndGet);
                throw cause;
            }).generate("go").onEvent(events::add);
            try {
                var failure = assertThrows(CancellationException.class, call::result);
                assertEquals(cause instanceof InterruptedException, Thread.currentThread().isInterrupted());
                assertTrue(port.get().isCancelled());
                assertSame(failure, assertThrows(CancellationException.class, call::result));
                call.cancel();
                assertEquals(1, releases.get());
                assertEquals(List.of(new Started(), new Failed(Failure.CANCELLED)), events);
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test void cancellationCanDrainAnSdkCallbackDuringDelivery() {
        var drained = new AtomicBoolean();
        var call = ModelClient.of((request, output) -> {
            output.onCancel(() -> {
                var last = CompletableFuture.runAsync(() ->
                        assertThrows(CancellationException.class, () -> output.text("late")));
                try {
                    last.get(2, TimeUnit.SECONDS);
                    drained.set(true);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            });
            output.text("first");
            return AssistantMessage.text("ignored");
        }).generate("go").onText(text -> { throw new IllegalStateException("disconnected"); });
        assertThrows(IllegalStateException.class, call::result);
        assertTrue(drained.get());
    }

    @Test void deepToolArgumentsFailWithAModelTerminalEvent() {
        rejects((request, output) -> {
            Object value = "leaf";
            for (int i = 0; i < 3000; i++) value = Map.of("child", value);
            var call = new ToolCallBlock("id", "read", JsonObject.of(Map.of("tree", value)));
            return new AssistantMessage(List.of(call), TOOL_USE);
        });
    }

    @Test void synchronousGatewayAndStreamingUseTheSameLazyCall() {
        var requests = new ArrayList<ModelRequest>();
        var events = new ArrayList<ModelEvent>();
        var answer = AssistantMessage.text("done");
        var client = ModelClient.of(request -> {
            requests.add(request);
            return answer;
        });
        Call<ModelEvent, AssistantMessage> call = client.generate("edit")
                .onText(ignored -> fail("should not invent deltas")).onEvent(events::add);
        assertTrue(requests.isEmpty());
        assertTrue(events.isEmpty());
        assertSame(answer, call.result());
        assertSame(answer, call.result());
        assertSame(answer, ((Completed) events.get(1)).message());
        assertEquals(List.of(ModelRequest.text("edit")), requests);
        assertEquals(List.of(new Started(), new Completed(answer)), events);
        assertThrows(IllegalStateException.class, () -> call.onEvent(events::add));
        client.generate("edit").result();
        assertEquals(2, requests.size());
    }

    @Test void modelOverrideIsScopedToOneRequest() {
        var fallback = new ModelRef("local", "chat");
        var explicit = new ModelRef("other", "review");
        var routes = new ArrayList<ModelRef>();
        var client = ModelClient.of(fallback, (request, output) -> {
            routes.add(request.model().orElseThrow());
            return AssistantMessage.text("ok");
        });
        var original = ModelRequest.text("edit");
        client.generate(original).result();
        client.generate(ModelRequest.builder().model(explicit).user("edit").build()).result();
        client.generate(original).result();
        assertTrue(original.model().isEmpty());
        assertEquals(List.of(fallback, explicit, fallback), routes);
    }

    @Test void mixedProgressKeepsIndicesAndDoesNotReconstructFinalContentFromFragments() {
        var a = new ToolCallBlock("a", "read", JsonObject.of(Map.of("id", 1)));
        var b = new ToolCallBlock("b", "read", JsonObject.of(Map.of("id", 2)));
        var summary = new ReasoningSummaryBlock("private summary");
        var text = TextBlock.of("checking");
        var response = new AssistantMessage(List.of(summary, text, a, b), TOOL_USE, Usage.of(90, 12),
                ResponseInfo.of("local", "editor"));
        var events = new ArrayList<ModelEvent>();
        var preview = new StringBuilder();
        var client = ModelClient.of((request, output) -> {
            output.emit(new BlockStarted(0, BlockType.REASONING_SUMMARY));
            output.emit(new ReasoningSummaryDelta(0, "private"));
            output.emit(new BlockCompleted(0, summary));
            output.emit(new TextDelta(1, "check"));
            output.emit(new ToolArgumentsDelta(2, "{"));
            output.emit(new ToolArgumentsDelta(3, "{\"id\":2}"));
            output.emit(new BlockCompleted(3, b));
            output.emit(new ToolArgumentsDelta(2, "\"id\":1}"));
            return response;
        });
        var answer = client.generate("compare").onEvent(events::add).onText(preview::append).result();
        assertEquals("check", preview.toString());
        assertEquals("checking", answer.text());
        assertEquals(List.of(a, b), answer.toolCalls());
        assertSame(response, answer);
        assertEquals(List.of(new Started(), new BlockStarted(0, BlockType.REASONING_SUMMARY),
                new ReasoningSummaryDelta(0, "private"), new BlockCompleted(0, summary),
                new BlockStarted(1, BlockType.TEXT), new TextDelta(1, "check"),
                new BlockStarted(2, BlockType.TOOL_CALL), new ToolArgumentsDelta(2, "{"),
                new BlockStarted(3, BlockType.TOOL_CALL), new ToolArgumentsDelta(3, "{\"id\":2}"),
                new BlockCompleted(3, b), new ToolArgumentsDelta(2, "\"id\":1}"),
                new BlockCompleted(1, text), new BlockCompleted(2, a), new Completed(response)), events);
        assertFalse(events.toString().contains("private"));
    }

    @Test void providerOutcomeIsPreservedEvenWhenTheLastStreamedBlockIsIncomplete() {
        for (var reason : List.of(ERROR, ABORTED, LENGTH)) {
            var message = new AssistantMessage(List.of(), reason, Usage.of(4, 1), ResponseInfo.unknown());
            var events = new ArrayList<ModelEvent>();
            var client = ModelClient.of((request, output) -> {
                output.emit(new ToolArgumentsDelta(0, "{"));
                return message;
            });
            assertSame(message, client.generate("edit").onEvent(events::add).result());
            assertEquals(List.of(new Started(), new BlockStarted(0, BlockType.TOOL_CALL),
                    new ToolArgumentsDelta(0, "{"), new Completed(message)), events);
        }
    }

    @Test void invalidStreamsCannotProduceSuccessfulCalls() {
        assertThrows(IllegalArgumentException.class, () -> new TextDelta(-1, "bad"));
        rejects((request, output) -> null);
        rejects((request, output) -> {
            output.text("a");
            output.emit(new ToolArgumentsDelta(0, "{"));
            return AssistantMessage.text("a");
        });
        rejects((request, output) -> {
            output.emit(new BlockCompleted(0, TextBlock.of("a")));
            output.text("b");
            return AssistantMessage.text("a");
        });
        rejects((request, output) -> {
            output.emit(new BlockCompleted(0, TextBlock.of("a")));
            return AssistantMessage.text("changed");
        });
        rejects((request, output) -> {
            output.emit(new ToolArgumentsDelta(0, "{}"));
            return AssistantMessage.text("ok");
        });
        rejects((request, output) -> {
            output.emit(new TextDelta(1, "missing"));
            return AssistantMessage.text("ok");
        });
    }

    private static void rejects(ModelAdapter adapter) {
        var events = new ArrayList<ModelEvent>();
        var call = ModelClient.of(adapter).generate("go").onEvent(events::add);
        assertThrows(ModelException.class, call::result);
        assertEquals(new Failed(Failure.MODEL), events.get(events.size() - 1));
        assertTrue(events.stream().noneMatch(Completed.class::isInstance));
    }

    @Test void invalidStreamStopsEvenIfTheGatewaySwallowsACallbackFailure() {
        var closed = new AtomicBoolean();
        rejects((request, output) -> {
            output.onCancel(() -> closed.set(true));
            output.text("a");
            assertThrows(IllegalArgumentException.class, () -> output.emit(new ToolArgumentsDelta(0, "{")));
            assertTrue(output.isCancelled());
            assertTrue(closed.get());
            assertThrows(CancellationException.class, () -> output.text("b"));
            return AssistantMessage.text("a");
        });
    }

    @Test void transportFailureAfterPartialResultsDoesNotLeakOrRetry() {
        var cause = new IOException("private token");
        var events = new ArrayList<ModelEvent>();
        var attempts = new AtomicInteger();
        var client = ModelClient.of((request, output) -> {
            attempts.incrementAndGet();
            output.text("private draft");
            throw cause;
        });
        var call = client.generate("go").onEvent(events::add);
        var failure = assertThrows(ModelException.class, call::result);
        assertSame(failure, assertThrows(ModelException.class, call::result));
        assertSame(cause, failure.getCause());
        assertEquals(1, attempts.get());
        assertFalse(failure.toString().contains("private"));
        assertFalse(events.toString().contains("private"));
        assertEquals(List.of(new Started(), new BlockStarted(0, BlockType.TEXT),
                new TextDelta(0, "private draft"), new Failed(Failure.MODEL)), events);
    }

    @Test void cancellationUnblocksTransportAndDiscardsItsReturnValue() throws Exception {
        var entered = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var events = new ArrayList<ModelEvent>();
        var client = ModelClient.of((request, output) -> {
            try (var ignored = output.onCancel(unblock::countDown)) {
                entered.countDown();
                unblock.await();
                assertTrue(output.isCancelled());
            }
            return AssistantMessage.text("discarded");
        });
        var call = client.generate("go").onEvent(events::add);
        var worker = CompletableFuture.supplyAsync(() -> assertThrows(CancellationException.class, call::result));
        try {
            entered.await();
            call.cancel();
            assertSame(worker.get(), assertThrows(CancellationException.class, call::result));
            assertEquals(List.of(new Started(), new Failed(Failure.CANCELLED)), events);
        } finally {
            unblock.countDown();
        }
    }

    @Test void listenerFailureCannotBeSwallowedByTheAdapter() {
        var error = new IllegalStateException("private listener");
        var events = new ArrayList<ModelEvent>();
        var outputRef = new AtomicReference<ModelOutput>();
        var client = ModelClient.of((request, output) -> {
            outputRef.set(output);
            assertThrows(CancellationException.class, () -> output.text("preview"));
            return AssistantMessage.text("ignored");
        });
        var call = client.generate("go").onEvent(events::add).onText(text -> { throw error; });
        assertSame(error, assertThrows(IllegalStateException.class, call::result).getCause());
        assertEquals(new Failed(Failure.LISTENER), events.get(events.size() - 1));
        assertThrows(IllegalStateException.class, () -> outputRef.get().text("late"));
        assertFalse(events.toString().contains("private"));
    }
}
