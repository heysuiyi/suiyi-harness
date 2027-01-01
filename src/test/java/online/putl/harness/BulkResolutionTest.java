package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static online.putl.harness.resource.ResourceAccess.Purpose.*;
import static online.putl.harness.runtime.tool.ExecutionMode.PARALLEL;
import static org.junit.jupiter.api.Assertions.*;

class BulkResolutionTest {
    static ResourceRef ref(int i) {
        return new ResourceRef("w", new ResourceId("main", "key"), Optional.of("v1"),
                Optional.of(new Selector("line", "" + i)));
    }

    static Resource item(ResourceRef ref) {
        return new Resource(ref, new ResourceDescriptor("line", "Title", "body"));
    }

    private static class Provider implements ResourceProvider {
        final EnumMap<ResourceAccess.Purpose, Integer> counts = new EnumMap<>(ResourceAccess.Purpose.class);

        Tool.Result read(ResourceCall call) {
            return call.observed(call.ref(), "read");
        }

        public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
            counts.merge(access.purpose(), 1, Integer::sum);
            return Optional.of(item(ref));
        }
    }

    private static class Bulk extends Provider {
        public Map<ResourceRef, Resource> resolveAll(ResourceAccess access, List<ResourceRef> refs) {
            counts.merge(access.purpose(), 1, Integer::sum);
            var result = new LinkedHashMap<ResourceRef, Resource>();
            for (int i = refs.size() - 1; i >= 0; i--) result.put(refs.get(i), item(refs.get(i)));
            return result;
        }
    }

    @Test void countsEachCheckpointAndPreservesOrderAcrossReversedMaps() {
        for (int n : List.of(1, 3, 10, 30)) {
            for (int k : List.of(1, 8)) {
                for (var provider : List.of(new Provider(), new Bulk())) {
                    var result = read(provider, n, k, 1);
                    int turns = (n + k - 1) / k + 1;
                    assertEquals(RunResult.Status.COMPLETED, result.status());
                    assertEquals(turns, result.trace().size());
                    assertEquals(IntStream.range(0, n).mapToObj(BulkResolutionTest::ref).toList(),
                            result.citations().stream().map(Citation::ref).toList());
                    int calls = provider instanceof Bulk ? 1 : n;
                    assertEquals(Map.of(DESCRIBE, calls, USE, 2 * n, SEND, turns * calls, CITE, calls), provider.counts);
                }
            }
        }
    }

    private RunResult read(Provider provider, int n) {
        return read(provider, n, 8, 1);
    }

    private RunResult read(Provider provider, int n, int k, int concurrency) {
        var workspace = Workspace.builder().provider("main", binding -> provider).resource("tools", ctx -> {
            var spec = new Tool.Spec("read", "Read", Map.of("ref", "token"));
            ctx.tool(ctx.resourceTools().on("main", spec, call -> true, provider::read), PARALLEL);
        }).build();
        var harness = Harness.builder().workspace(workspace).maxCallsPerTurn(k).maxTurns(n + 1)
                .maxConcurrency(concurrency).maxToolCalls(n).decisions(req -> {
            int from = req.observations().size();
            if (from == n) {
                var sources = IntStream.range(0, n).mapToObj(i -> req.resources().sources().get("c" + i))
                        .filter(Objects::nonNull);
                return new Decision.Finish("done").citing(sources.toArray(String[]::new));
            }
            var calls = IntStream.range(from, Math.min(n, from + k)).mapToObj(i ->
                    new Decision.Use(new Tool.Call("c" + i, "read", Map.of("ref",
                            req.resources().targets().get(i).token())))).toList();
            return calls.size() == 1 ? calls.get(0) : new Decision.Batch(calls);
        }).build();
        try (var h = harness.openWorkspace("w", "actor"); var s = h.conversation()) {
            return s.prompt(new TaskRequest("read", IntStream.range(0, n).mapToObj(BulkResolutionTest::ref).toList(),
                    WorkspaceFocus.EMPTY)).result();
        }
    }

    /** Force the first wave to overlap. Delay models service latency only, never a correctness threshold. */
    private static final class Service extends Bulk {
        private final CyclicBarrier first;
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();
        private final int delayMillis;

        Service(int concurrency, int delayMillis) {
            this.first = new CyclicBarrier(concurrency);
            this.delayMillis = delayMillis;
        }

        @Override Tool.Result read(ResourceCall call) {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                int index = Integer.parseInt(call.invocation().call().id().substring(1));
                if (index < first.getParties()) first.await(3, TimeUnit.SECONDS);
                if (delayMillis > 0) Thread.sleep(delayMillis);
                if (index == 3) throw new IllegalStateException("service unavailable");
                return super.read(call);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            } catch (java.util.concurrent.BrokenBarrierException | java.util.concurrent.TimeoutException e) {
                throw new AssertionError(e);
            } finally {
                active.decrementAndGet();
            }
        }
    }

    @Test @Timeout(12) void threeSelectionsTakeTwoTurnsAtEitherCapacity() {
        for (int capacity : List.of(1, 2)) {
            var provider = new Service(capacity, 0);
            var result = read(provider, 3, 3, capacity);
            assertEquals(RunResult.Status.COMPLETED, result.status());
            assertEquals(2, result.trace().size());
            assertEquals(capacity, provider.peak.get());
            assertEquals(List.of("c0", "c1", "c2"), result.observations().stream().map(o -> o.call().id()).toList());
            assertEquals(List.of(ref(0), ref(1), ref(2)), result.citations().stream().map(Citation::ref).toList());
        }
    }

    @Test @Timeout(45) void measureSlowServiceWithPartialFailure() {
        for (int capacity : List.of(1, 4)) {
            for (int k : List.of(1, 8)) {
                if (k < capacity) continue;
                var samples = new long[20];
                for (int i = -2; i < samples.length; i++) {
                    var provider = new Service(capacity, 3);
                    long start = System.nanoTime();
                    var result = read(provider, 8, k, capacity);
                    if (i >= 0) samples[i] = System.nanoTime() - start;
                    assertEquals(RunResult.Status.COMPLETED, result.status());
                    assertEquals(8 / k + 1, result.trace().size());
                    assertEquals(capacity, provider.peak.get());
                    assertEquals(0, provider.active.get());
                    assertEquals(Map.of(DESCRIBE, 1, USE, 16, SEND, 8 / k + 1, CITE, 1), provider.counts);
                    assertEquals(8, result.observations().size());
                    assertEquals(online.putl.harness.runtime.observation.Observation.Status.FAILED,
                            result.observations().get(3).status());
                    assertEquals(IntStream.range(0, 8).filter(x -> x != 3).mapToObj(BulkResolutionTest::ref).toList(),
                            result.citations().stream().map(Citation::ref).toList());
                }
                Arrays.sort(samples);
                System.out.printf(Locale.ROOT, "slow-service k=%d peak=%d failed=1/8 p50=%.2fms p95=%.2fms%n",
                        k, capacity, samples[9] / 1e6, samples[18] / 1e6);
            }
        }
    }

    @Test void omissionsCannotGrantSendOrCitationRights() {
        for (var blocked : List.of(DESCRIBE, SEND, CITE)) {
            var result = read(new Bulk() {
                public Map<ResourceRef, Resource> resolveAll(ResourceAccess access, List<ResourceRef> refs) {
                    var values = super.resolveAll(access, refs);
                    if (access.purpose() == blocked) values.remove(ref(0));
                    return values;
                }
            }, 3);
            assertEquals(RunResult.Status.DENIED, result.status());
            assertTrue(result.citations().isEmpty());
        }
    }

    @Test void rejectsExtraKeysWrongScopeAndChangedVersionsOrSelectors() {
        var other = new ResourceRef("other", ref(0).id());
        var newer = new ResourceRef("w", ref(0).id(), Optional.of("v2"), ref(0).selector());
        for (var invalid : List.of(ref(1), other, newer, ref(8))) {
            var result = read(new Bulk() {
                public Map<ResourceRef, Resource> resolveAll(ResourceAccess access, List<ResourceRef> refs) {
                    var values = super.resolveAll(access, refs);
                    values.put(invalid.equals(ref(8)) ? invalid : ref(0), item(invalid));
                    return values;
                }
            }, 2);
            assertEquals(invalid.equals(other) || invalid.equals(ref(8))
                    ? RunResult.Status.DENIED : RunResult.Status.CONFLICT, result.status());
            assertTrue(result.trace().isEmpty());
        }
    }

    @Test void uiGroupsByProviderAndOmitsInvisibleRefs() {
        var provider = new Bulk();
        var workspace = Workspace.builder().provider("main", b -> provider).provider("other", b -> provider).build();
        var harness = Harness.builder().workspace(workspace).decisions(r -> fail()).build();
        var other = new ResourceRef("w", new ResourceId("other","b"));
        try (var space = harness.openWorkspace("w", "ui")) {
            var result = space.resources().resolveAll(List.of(ref(0), other, ref(1), ref(0),
                    new ResourceRef("wrong", ref(0).id())));
            assertEquals(List.of(ref(0), other, ref(1)), List.copyOf(result.keySet()));
            assertEquals(2, provider.counts.get(DESCRIBE));
        }
    }
}
