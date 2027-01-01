package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.client.*;
import online.putl.harness.core.RunResult;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static online.putl.harness.ResourceFixture.*;
import static online.putl.harness.ToolFixture.*;
import static online.putl.harness.approval.ApprovalDecision.*;
import static online.putl.harness.core.RunResult.Status.*;
import static online.putl.harness.resource.ResourceAccess.Purpose.*;
import static online.putl.harness.runtime.tool.ExecutionMode.*;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalDispatchTest {
    private final ResourceRef pinned = new ResourceRef("w", new ResourceId("main", "private-id"),
            Optional.of("private-version"), Optional.empty());
    private final TaskRequest task = new TaskRequest("check", List.of(pinned), WorkspaceFocus.EMPTY);
    private final Set<ResourceAccess.Purpose> denied = EnumSet.noneOf(ResourceAccess.Purpose.class);
    private final List<ResourceEvent> events = new ArrayList<>();
    private final List<PendingBatch> drafts = new ArrayList<>();
    private int reviews, authorized, executed, models;

    private Harness resources(Approval policy) {
        var workspace = Workspace.builder().provider("main", binding -> (access, ref) ->
                denied.contains(access.purpose()) ? Optional.empty()
                        : Optional.of(new Resource(pinned, new ResourceDescriptor("draft", "selected", ""))))
                .communication(ctx -> new Communication() {
                    @Override public Optional<String> deferTools(PendingBatch batch) {
                        drafts.add(batch);
                        return Optional.of("private-receipt");
                    }
                }).resource("inspect", ctx -> {
                    ctx.on(ResourceEvent.class, (role, event) -> events.add(event));
                    ctx.tool(ctx.resourceTools().on("main", INSPECT, call -> {
                        authorized++;
                        call.observed(pinned, "not evidence");
                        return true;
                    }, call -> {
                        executed++;
                        return call.observed(pinned, "read");
                    }), SERIAL, ReviewSpec.of(RiskLevel.HIGH));
                }).build();
        return Harness.builder().standardApprovals().approvalMode("review", "n", "d", r -> {
            reviews++;
            return policy.review(r);
        }).workspace(workspace).decisions(r -> {
            models++;
            assertFalse(r.toString().contains("private-"));
            if (r.turn() == 1) return inspect("first", first(r));
            assertFalse(r.toString().contains("not evidence"));
            return new Decision.Finish("done");
        }).build();
    }

    private RunResult run(Harness h, String mode) {
        try (var handle = h.openWorkspace("w", "user"); var s = handle.conversation()) {
            return s.prompt(task).approvalMode(mode).result();
        }
    }

    @Test void waitingHasAStableReferenceAndNoReadOrCitation() {
        var result = run(resources(r -> fail()), "manual");
        assertEquals(NEEDS_INPUT, result.status());
        assertEquals(pinned, drafts.get(0).items().get(0).command().orElseThrow().resource().orElseThrow());
        assertTrue(result.citations().isEmpty());
        assertTrue(result.observations().isEmpty());
        assertTrue(events.isEmpty());
        assertEquals(1, authorized);
        assertEquals(0, executed);
    }

    @Test void reopenedStageRechecksDiscoveredResourcesAndPreservesAliasesWithoutReplayingTools() {
        var store = ConversationStore.memory();
        var searches = new AtomicInteger();
        var alias = new AtomicReference<String>();
        var source = new AtomicReference<String>();
        var item = new Resource(pinned, new ResourceDescriptor("draft", "selected", ""));
        Discoverable provider = new Discoverable() {
            @Override public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
                return denied.contains(access.purpose()) ? Optional.empty() : Optional.of(item);
            }
            @Override public ResourcePage discover(ResourceAccess access, ResourceQuery query) {
                searches.incrementAndGet();
                return new ResourcePage(List.of(item), Optional.of("private-cursor"));
            }
        };
        var workspace = Workspace.builder().provider("main", binding -> provider)
                .communication(ctx -> new Communication() {
                    @Override public Optional<String> deferTools(PendingBatch batch) { return Optional.of("batch"); }
                }).resource("tools", ctx -> {
                    var tools = ctx.resourceTools();
                    ctx.tool(tools.discoveryTool("find", "main"), SERIAL, ReviewSpec.of(RiskLevel.LOW));
                    ctx.tool(tools.on("main", INSPECT, call -> true, call -> {
                        executed++;
                        return call.observed(pinned, "text");
                    }), SERIAL, ReviewSpec.of(RiskLevel.LOW));
                    var edit = new Tool.Spec("edit", "Edit", Map.of("ref", "target"));
                    ctx.tool(tools.on("main", edit, call -> true, call -> fail()), SERIAL, ReviewSpec.of(RiskLevel.HIGH));
                }).build();
        var app = Harness.builder().standardApprovals().workspace(workspace).decisions(request -> {
            models++;
            return switch (request.turn()) {
                case 1 -> useTool("search", "find", Map.of("text", "draft", "cursor", ""));
                case 2 -> {
                    alias.set(first(request));
                    yield inspect("read", alias.get());
                }
                case 3 -> {
                    source.set(request.resources().sources().get("read"));
                    yield useTool("write", "edit", Map.of("ref", alias.get()));
                }
                default -> {
                    assertEquals(alias.get(), first(request));
                    assertEquals(Map.of("read", source.get()), request.resources().sources());
                    assertTrue(request.resources().cursors().containsKey("search"));
                    yield new Decision.Finish("ok").citing(source.get());
                }
            };
        }).build();
        try (var w = app.openWorkspace("w", "user"); var chat = w.conversation(store)) {
            assertEquals(NEEDS_INPUT, chat.prompt("check").result().status());
        }
        try (var w = app.openWorkspace("w", "user"); var chat = w.conversation(store)) {
            chat.recordToolResults("batch", List.of(ToolOutcome.denied(0, "declined")));
            denied.add(SEND);
            assertEquals(DENIED, chat.resume("batch").result().status());
            assertEquals(3, models);
            denied.clear();
            var result = chat.resume("batch").result();
            assertEquals(COMPLETED, result.status());
            assertEquals(1, result.citations().size());
            assertEquals(1, executed);
            assertEquals(1, searches.get());
        }
    }

    @Test void onlyExecutedReadsProduceEvidenceAndOnlyWhileSendIsStillPermitted() {
        var result = run(resources(r -> {
            denied.add(SEND);
            return r.decide(i -> ALLOW);
        }), "review");
        assertEquals(DENIED, result.status());
        assertEquals(1, models);
        assertEquals(1, authorized);
        assertEquals(1, executed);
        assertEquals(1, events.size());
        assertEquals("read", result.observations().get(0).text());
    }

    @Test void useIsCheckedBeforeAndAfterReviewAndFullAccessCannotGrantIt() {
        var h = resources(r -> {
            denied.add(USE);
            return r.decide(i -> ALLOW);
        });
        for (var mode : List.of("review", "review", "full-access")) {
            var result = run(h, mode);
            assertEquals(COMPLETED, result.status());
            assertEquals(Observation.Status.DENIED, result.observations().get(0).status());
        }
        assertEquals(1, reviews);
        assertEquals(1, authorized);
        assertEquals(0, executed);
        assertTrue(events.isEmpty());
    }

    @Test void permissionLostDuringPreflightExcludesTheEarlierPositionFromReview() {
        var revoked = new AtomicBoolean();
        var tool = Tool.of(spec("read", "read"), i -> {
            if (i.call().id().equals("second")) revoked.set(true);
            return true;
        }, i -> i.call().id());
        var calls = Decision.batch(useTool("first", "read").call(), useTool("second", "read").call());
        var result = Harness.builder().decisions(thenFinish(calls, "ok")).maxCallsPerTurn(2)
                .tool(tool, SERIAL, ReviewSpec.of(RiskLevel.LOW))
                .workspace(ctx -> ctx.guard(i -> !revoked.get() || i.call().id().equals("second")))
                .approvalMode("custom", "n", "d", request -> {
                    assertEquals(List.of(1), request.items().stream().map(ApprovalItem::index).toList());
                    return request.decide(i -> ALLOW);
                }).defaultApproval("custom").build().run("test").result();
        assertEquals(COMPLETED, result.status());
        assertEquals(Observation.Status.DENIED, result.observations().get(0).status());
        assertEquals("second", result.observations().get(1).text());
    }

    @Test void queuedParallelCallChecksTheGrantAfterAWorkerBecomesFree() {
        var revoked = new AtomicBoolean();
        var ran = ConcurrentHashMap.<String>newKeySet();
        var gate = new CyclicBarrier(2, () -> revoked.set(true));
        var tool = Tool.of(spec("read", "read"), i -> { authorized++; return true; }, i -> {
            assertNotEquals("c", i.call().id());
            ran.add(i.call().id());
            gate.await(5, TimeUnit.SECONDS);
            return "ok";
        });
        var batch = Decision.batch(useTool("a", "read").call(), useTool("b", "read").call(), useTool("c", "read").call());
        var result = Harness.builder().decisions(thenFinish(batch, "ok")).maxCallsPerTurn(3).maxConcurrency(2)
                .standardApprovals().tool(tool, PARALLEL, ReviewSpec.of(RiskLevel.LOW))
                .workspace(ctx -> ctx.guard(i -> !revoked.get())).build().run("read").result();
        assertEquals(COMPLETED, result.status());
        assertEquals(Set.of("a", "b"), ran);
        assertEquals(3, authorized);
        assertEquals(Observation.Status.DENIED, result.observations().get(2).status());
    }

    @Test void incompleteStreamAndOutputFailureDoNotReachPreflight() {
        var tool = Tool.of(spec("read", "read"), i -> fail(), i -> fail());
        var builder = Harness.builder().tool(tool, SERIAL, ReviewSpec.of(RiskLevel.LOW))
                .approvalMode("custom", "custom", "custom", r -> fail()).defaultApproval("custom")
                .decisions((StreamingDecisionSource) (r, stream) -> {
                    stream.accept("tool preview");
                    throw new IllegalStateException("truncated");
                });
        assertEquals(MODEL_FAILED, builder.build().run("read").result().status());
        var result = builder.workspace(ctx -> ctx.communication(new Communication() {
            @Override public void progress(Role role, online.putl.harness.core.StreamDelta delta) {
                throw new IllegalStateException("disconnected");
            }
        })).build().run("read").result();
        assertEquals(RUNTIME_FAILED, result.status());
        assertEquals(RunResult.Failure.Source.OUTPUT, result.failure().orElseThrow().source());
    }

    @Test void repetitionCheckStillPrecedesReviewAndEachNewTaskStartsWithAnEmptyHistory() {
        var h = Harness.builder().decisions(r -> useTool("call-" + r.turn(), "read"))
                .approvalMode("custom", "Custom", "review", r -> {
                    reviews++;
                    assertEquals(RiskLevel.LOW, r.items().get(0).risk());
                    return r.decide(i -> ALLOW);
                }).defaultApproval("custom").stopOnRepetition(2, Set.of("read"))
                .tool(Tool.of(spec("read", "read"), i -> true, i -> "same"), SERIAL, ReviewSpec.of(RiskLevel.LOW))
                .build();
        try (var s = h.conversation()) {
            assertEquals(NO_PROGRESS, s.prompt("read").result().status());
            assertEquals(2, reviews);
            assertEquals(NO_PROGRESS, s.prompt("read").result().status());
            assertEquals(4, reviews);
        }
    }
}
