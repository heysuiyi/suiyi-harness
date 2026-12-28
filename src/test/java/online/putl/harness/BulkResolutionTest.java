package online.putl.harness;

import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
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
            for (var provider : List.of(new Provider(), new Bulk())) {
                var result = read(provider, n);
                int turns = (n + 7) / 8 + 1;
                assertEquals(RunResult.Status.COMPLETED, result.status());
                assertEquals(turns, result.trace().size());
                assertEquals(IntStream.range(0,n).mapToObj(BulkResolutionTest::ref).toList(),
                        result.citations().stream().map(Citation::ref).toList());
                int calls = provider instanceof Bulk ? 1 : n;
                assertEquals(Map.of(DESCRIBE, calls, USE, 2*n, SEND, turns*calls, CITE, calls), provider.counts);
            }
        }
    }

    private RunResult read(Provider provider, int n) {
        var workspace = Workspace.builder().provider("main", binding -> provider).resource("tools", ctx -> {
            var spec = new Tool.Spec("read", "Read", Map.of("ref", "token"));
            ctx.tool(ctx.resourceTools().on("main", spec, call -> true,
                    call -> call.observed(call.ref(), "read")), PARALLEL);
        }).build();
        var harness = Harness.builder().workspace(workspace).maxCallsPerTurn(8).maxToolCalls(n).model(req -> {
            int from = req.observations().size();
            if (from == n) {
                var sources = IntStream.range(0, n).mapToObj(i -> req.resources().sources().get("c" + i));
                return new Decision.Finish("done").citing(sources.toArray(String[]::new));
            }
            var calls = IntStream.range(from, Math.min(n, from + 8)).mapToObj(i ->
                    new Decision.Use(new Tool.Call("c" + i, "read", Map.of("ref",
                            req.resources().targets().get(i).token())))).toList();
            return calls.size() == 1 ? calls.get(0) : new Decision.Batch(calls);
        }).build();
        try (var h = harness.openWorkspace("w", "actor"); var s = h.openSession()) {
            return s.run(new TaskRequest("read", IntStream.range(0,n).mapToObj(BulkResolutionTest::ref).toList(),
                    WorkspaceFocus.EMPTY));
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
        var harness = Harness.builder().workspace(workspace).model(r -> fail()).build();
        var other = new ResourceRef("w", new ResourceId("other","b"));
        try (var space = harness.openWorkspace("w", "ui")) {
            var result = space.resources().resolveAll(List.of(ref(0), other, ref(1), ref(0),
                    new ResourceRef("wrong", ref(0).id())));
            assertEquals(List.of(ref(0), other, ref(1)), List.copyOf(result.keySet()));
            assertEquals(2, provider.counts.get(DESCRIBE));
        }
    }
}
