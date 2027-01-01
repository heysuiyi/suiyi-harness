package online.putl.harness.call;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class CallTest {
    @FunctionalInterface
    private interface Body { String run(Probe call) throws Exception; }

    private static final class Probe extends AbstractCall<String, String> {
        private final Body body;

        Probe(Body body) { this.body = body; }

        @Override protected String execute() {
            try {
                return body.run(this);
            } catch (RuntimeException error) {
                throw error;
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        }
        @Override protected String completed(String result) { return "done:" + result; }
        @Override protected String failed(RuntimeException error) { return "failed:" + error.getClass().getSimpleName(); }
    }

    private static <T> FutureTask<T> fork(Callable<T> work) {
        var task = new FutureTask<>(work);
        var thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    @Test void lazyOrderedDeliveryAndOneResultEvenWhenTerminalListenerFails() {
        var events = new ArrayList<String>();
        var count = new AtomicInteger();
        var call = new Probe(active -> {
            count.incrementAndGet();
            active.emit("preview");
            return "final";
        });
        assertSame(call, call.onEvent(event -> {
            assertThrows(IllegalStateException.class, call::result);
            events.add("first:" + event);
            if (event.startsWith("done:")) {
                call.cancel();
                throw new IllegalStateException();
            }
        }).onEvent(events::add));
        assertEquals(0, count.get());
        assertTrue(events.isEmpty());
        assertEquals("final", call.result());
        assertSame(call.result(), call.result());
        assertEquals(1, count.get());
        assertFalse(call.isCancelled());
        assertThrows(IllegalStateException.class, () -> call.onEvent(events::add));
        call.emit("late");
        assertEquals(List.of("first:preview", "preview", "first:done:final", "done:final"), events);
    }

    @Test void simultaneousWaitersShareTheSameFailureAfterTheTerminalEvent() throws Exception {
        var failure = new IllegalArgumentException();
        var count = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var call = new Probe(active -> {
            count.incrementAndGet();
            throw failure;
        });
        call.onEvent(event -> {
            entered.countDown();
            release.join();
        });
        var first = fork(() -> assertThrows(IllegalArgumentException.class, call::result));
        entered.await();
        try {
            var second = fork(() -> assertThrows(IllegalArgumentException.class, call::result));
            assertFalse(second.isDone());
            assertThrows(IllegalStateException.class, () -> call.onEvent(ignored -> {}));
            release.complete(null);
            assertSame(failure, first.get());
            assertSame(failure, second.get());
            assertEquals(1, count.get());
        } finally {
            release.complete(null);
        }
    }

    @Test void deliveryFailureSurvivesProducerRecoveryWithoutLeakingTheListenerCause() {
        var events = new ArrayList<String>();
        var secret = new IllegalStateException("private");
        var call = new Probe(active -> {
            var error = assertThrows(CancellationException.class, () -> active.emit("preview"));
            assertNull(error.getCause());
            assertFalse(error.toString().contains("private"));
            assertTrue(active.isCancelled());
            assertThrows(CancellationException.class, () -> active.emit("another"));
            return "ignored";
        });
        call.onEvent(event -> { throw secret; }).onEvent(events::add);
        var failure = assertThrows(IllegalStateException.class, call::result);
        assertSame(secret, failure.getCause());
        assertSame(failure, assertThrows(IllegalStateException.class, call::result));
        assertEquals(List.of("failed:IllegalStateException"), events);
    }

    @Test void cancellationBeforeStartNeverInvokesTheProducer() {
        var call = new Probe(active -> fail("must stay lazy"));
        var events = new ArrayList<String>();
        call.onEvent(events::add);
        call.cancel();
        call.cancel();
        assertTrue(call.isCancelled());
        var error = assertThrows(CancellationException.class, call::result);
        assertSame(error, assertThrows(CancellationException.class, call::result));
        assertEquals(List.of("failed:CancellationException"), events);
    }

    @Test void cancellingUnblocksProducerAndClosesOnlyActiveRegistrations() throws Exception {
        var hooks = new ArrayList<String>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var call = new Probe(active -> {
            active.onCancel(() -> hooks.add("closed")).close();
            active.onCancel(() -> { throw new IllegalStateException(); });
            active.onCancel(() -> {
                assertThrows(IllegalStateException.class, active::result);
                hooks.add("active");
                release.countDown();
            });
            entered.countDown();
            release.await();
            active.onCancel(() -> hooks.add("late"));
            throw new IllegalStateException("transport closed");
        });
        var worker = fork(() -> assertThrows(CancellationException.class, call::result));
        entered.await();
        call.cancel();
        call.cancel();
        assertSame(worker.get(), assertThrows(CancellationException.class, call::result));
        assertEquals(List.of("active", "late"), hooks);
    }

    @Test void aProducerThreadCallbackCannotWaitOnItselfOrBlockCancellation() {
        var call = new Probe(active -> {
            fork(() -> assertThrows(CancellationException.class, () -> active.emit("preview"))).get();
            return "ignored";
        });
        var reentry = new AtomicReference<RuntimeException>();
        call.onEvent(event -> {
            if (!event.equals("preview")) return;
            reentry.set(assertThrows(IllegalStateException.class, call::result));
            try {
                fork(() -> { call.cancel(); return null; }).get(2, TimeUnit.SECONDS);
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        });
        assertThrows(CancellationException.class, call::result);
        assertNotNull(reentry.get());
    }
}
