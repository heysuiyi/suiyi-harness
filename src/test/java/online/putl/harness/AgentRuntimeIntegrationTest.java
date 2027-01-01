package online.putl.harness;

import online.putl.harness.agent.AgentInterceptor;
import online.putl.harness.client.TurnBudget;
import online.putl.harness.core.RunCall;
import online.putl.harness.model.*;
import online.putl.harness.model.content.*;
import online.putl.harness.model.message.*;
import online.putl.harness.observability.RunEvent;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.*;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentRuntimeIntegrationTest {
    private static final Tool.Spec PING = new Tool.Spec("ping", "Check status", Map.of());

    private static AssistantMessage call(String name, JsonObject arguments) {
        return new AssistantMessage(List.of(new ToolCallBlock("1", name, arguments)), StopReason.TOOL_USE);
    }

    private static List<Message> dialogue(ModelRequest request) {
        return request.messages().stream().filter(m -> !(m instanceof SystemMessage)).toList();
    }

    @Test void anInjectedPolicyCanDenyAnOtherwisePermittedToolBeforeDispatch() {
        var approved = new AtomicBoolean(false);
        var executions = new AtomicInteger();
        var app = Harness.builder().model(ModelClient.of(request -> {
            if (dialogue(request).size() == 1) return call("ping", JsonObject.empty());
            var result = assertInstanceOf(ToolResultMessage.class, dialogue(request).get(2));
            assertEquals(!approved.get(), result.isError());
            return AssistantMessage.text("checked");
        })).toolPolicy(invocation -> approved.get())
                .tool(Tool.of(PING, i -> true, i -> "pong" + executions.incrementAndGet())).build();
        assertEquals(Observation.Status.DENIED, app.run("check").result().observations().get(0).status());
        assertEquals(0, executions.get());
        approved.set(true);
        assertEquals(Observation.Status.SUCCESS, app.run("check").result().observations().get(0).status());
        assertEquals(1, executions.get());
    }

    @Test void aReportedFailureReturnsAnErrorToTheModelAndHasAKnownToolOutcome() {
        var events = new ArrayList<RunEvent>();
        var builder = Harness.builder().model(ModelClient.of(request -> {
            if (dialogue(request).size() == 1) return call("ping", JsonObject.empty());
            var result = assertInstanceOf(ToolResultMessage.class, dialogue(request).get(2));
            assertTrue(result.isError());
            assertEquals(List.of(TextBlock.of("exit code 1")), result.content());
            return AssistantMessage.text("failed");
        })).tool(Tool.of(PING, i -> true, (i, out) -> Tool.Result.failed("exit code 1")))
                .observe(events::add);
        assertEquals(COMPLETED, builder.build().run("check").result().status());
        var event = events.stream().filter(RunEvent.ToolFinished.class::isInstance)
                .map(RunEvent.ToolFinished.class::cast).findFirst().orElseThrow();
        assertEquals(RunEvent.ToolOutcome.RETURNED, event.outcome());
        assertEquals(Observation.Status.FAILED, event.observationStatus().orElseThrow());
        assertEquals(RUNTIME_FAILED, builder.stopOnToolFailure().build().run("check").result().status());
        assertThrows(IllegalArgumentException.class, () -> Tool.Result.failed(" "));
    }

    @Test void nestedToolInputIsValidatedAndDispatchedWithoutStringConversion() {
        var parameters = JsonObject.of(Map.of("type", "object", "additionalProperties", false,
                "properties", Map.of("ids", Map.of("type", "array", "items", Map.of("type", "integer")),
                        "active", Map.of("type", "boolean")), "required", List.of("ids")));
        var ids = JsonObject.of(Map.of("ids", List.of(1, 3), "active", false));
        var spec = new Tool.Spec("select", "Select rows", parameters);
        var dispatched = new AtomicInteger();
        var app = Harness.builder().tools(Tool.of(spec, ignored -> true, invocation -> {
            assertEquals(ids, invocation.call().jsonArguments());
            dispatched.incrementAndGet();
            return "two rows";
        })).model(ModelClient.of(request -> {
            assertSame(parameters, request.tools().get(0).parameters());
            if (dialogue(request).size() > 1) return AssistantMessage.text("ok");
            return call("select", dispatched.get() == 0 ? ids : JsonObject.of(Map.of("ids", List.of("wrong"))));
        })).build();
        assertEquals(COMPLETED, app.run("test").result().status());
        assertEquals(REJECTED, app.run("test").result().status());
        assertEquals(1, dispatched.get());
        assertThrows(IllegalArgumentException.class, () -> new Tool.Spec("bad", "bad", JsonObject.of(
                Map.of("type", "object", "properties", Map.of(), "unknown", true))));
    }

    @Test void followUpAndSteeringKeepTheOrderAcrossMultipleToolBatches() {
        var received = new ArrayList<List<Message>>();
        var tool = call("ping", JsonObject.empty());
        var answer = AssistantMessage.text("first result");
        var times = new AtomicInteger();
        var app = Harness.builder().model(ModelClient.of(request -> {
            received.add(dialogue(request));
            return switch (received.size()) {
                case 1 -> answer;
                case 2, 3 -> tool;
                default -> AssistantMessage.text("verified");
            };
        })).tool(Tool.of(PING, i -> true, i -> "pong" + times.incrementAndGet())).build();
        try (var chat = app.conversation()) {
            var call = chat.prompt("start").followUp("verify");
            var turns = new ArrayList<Integer>();
            call.onEvent(event -> {
                if (event instanceof RunCall.TurnStarted started) turns.add(started.turn());
                if (event instanceof RunCall.MessageAdded added && added.message() == tool && times.get() == 0) {
                    call.steer("check once more");
                }
            });
            assertEquals(COMPLETED, call.result().status());
            assertEquals(List.of(1, 2, 3, 4), turns);
            assertEquals(chat.messages().subList(0, chat.messages().size() - 1), received.get(3));
            assertEquals(UserMessage.text("verify"), received.get(3).get(2));
            assertEquals(UserMessage.text("check once more"), received.get(3).get(5));
            assertEquals(2, times.get());
            var previous = chat.messages();
            assertEquals(COMPLETED, chat.prompt("report").result().status());
            assertEquals(previous, received.get(4).subList(0, previous.size()));
            assertEquals(2, times.get());
        }
    }

    @Test void removedToolAndExplicitNoneCannotBeCalledFromMemory() {
        var intercepted = new AtomicReference<ModelRequest>();
        var authorized = new AtomicReference<ModelRequest>();
        var app = Harness.builder().model(ModelClient.of(request -> {
            assertSame(intercepted.get(), request);
            assertSame(authorized.get(), request);
            return call("ping", JsonObject.empty());
        })).tool(Tool.of(PING, i -> fail("hidden"), i -> fail("hidden")))
                .interceptor(new AgentInterceptor() {
                    @Override public ModelRequest prepareRequest(ModelRequest request, TurnBudget budget) {
                        var actual = request.options().toolChoice().isEmpty()
                                ? new ModelRequest(request.model(), request.messages(), List.of(), request.options()) : request;
                        intercepted.set(actual);
                        return actual;
                    }
                }).workspace(c -> c.authorizingRequests(turn -> {
                    authorized.set(turn.modelInput().orElseThrow());
                    return true;
                })).build();
        assertEquals(REJECTED, app.run("try hidden").result().status());
        assertEquals(REJECTED, app.run("none").options(GenerationOptions.builder()
                .toolChoice(GenerationOptions.ToolChoice.NONE).build()).result().status());
    }

    @Test void routesArePerRunAndAnInterceptorCannotEscapeTheTurnLimit() {
        var one = new ModelRef("local", "1");
        var two = new ModelRef("local", "2");
        var routes = new ArrayList<ModelRef>();
        ModelAdapter adapter = (request, output) -> {
            routes.add(request.model().orElseThrow());
            return AssistantMessage.text("ok");
        };
        var app = Harness.builder().model(ModelClient.of(one, new ModelCatalog(Map.of(one, adapter, two, adapter))))
                .maxTurns(2).interceptor(new AgentInterceptor() {
                    @Override public Optional<String> followUp(AssistantMessage message) {
                        return Optional.of("again");
                    }
                }).build();
        try (var chat = app.conversation()) {
            assertEquals(TURN_LIMIT, chat.prompt("alt").model(two).result().status());
            assertEquals(TURN_LIMIT, chat.prompt("default").result().status());
            assertEquals(List.of(two, two, one, one), routes);
        }
    }
}
