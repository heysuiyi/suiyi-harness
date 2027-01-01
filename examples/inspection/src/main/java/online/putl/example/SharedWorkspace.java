package online.putl.example;

import online.putl.harness.ContextAssembler;
import online.putl.harness.Harness;
import online.putl.harness.HarnessRuntime;
import online.putl.harness.Role;
import online.putl.harness.TaskRequest;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.core.RunResult;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.tool.Tool;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** A console UI and deterministic model using only the published Java surface. */
public final class SharedWorkspace {
    record Login(String site, Set<String> devices) {}

    record Sample(String id, String station, int temperature, String version) {
        Resource describe(String site) {
            var ref = new ResourceRef(site, new ResourceId("sensors", id), Optional.of(version), Optional.empty());
            return new Resource(ref, new ResourceDescriptor("sensor", station, "Temperature in Celsius"));
        }
    }

    record Sensors(List<Sample> samples) implements Discoverable {
        private List<Sample> allowed(ResourceAccess access) {
            var login = access.scope(Login.class);
            if (!login.site().equals(access.workspaceId())
                    || access.role().filter(role -> !role.id().equals("reader")).isPresent()) return List.of();
            return samples.stream().filter(sample -> login.devices().contains(sample.id())).toList();
        }

        @Override public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
            return allowed(access).stream().filter(sample -> sample.id().equals(ref.id().key()))
                    .map(sample -> sample.describe(access.workspaceId())).map(item -> {
                        if (ref.selector().isPresent() || ref.revision().isPresent()
                                && !ref.revision().equals(item.ref().revision())) throw new ResourceConflictException();
                        return item;
                    }).findFirst();
        }

        @Override public ResourcePage discover(ResourceAccess access, ResourceQuery query) {
            if (query.cursor().isPresent()) throw new IllegalArgumentException("Single page only");
            var items = allowed(access).stream().filter(sample -> sample.station().contains(query.text()))
                    .limit(query.limit()).map(sample -> sample.describe(access.workspaceId())).toList();
            return new ResourcePage(items, Optional.empty());
        }

        Tool.Result inspect(ResourceCall call) {
            var sample = allowed(call.access()).stream()
                    .filter(s -> s.describe(call.access().workspaceId()).ref().equals(call.ref()))
                    .findFirst().orElseThrow(SecurityException::new);
            return call.observed(sample.describe(call.access().workspaceId()).ref(),
                    sample.station() + " measured " + sample.temperature() + " C");
        }
    }

    private static Decision decide(TurnRequest request) {
        var resources = request.resources();
        if (resources.sources().containsKey("measure")) {
            String value = request.sourceText("measure").orElseThrow();
            return new Decision.Finish(value).citing(resources.sources().get("measure"));
        }
        if (request.turn() == 1 && resources.targets().isEmpty()) {
            String task = request.messages().stream().filter(b -> b.kind() == ContextAssembler.Kind.TASK)
                    .findFirst().orElseThrow().text();
            String query = task.replaceFirst("(?i)^find and read ", "").strip();
            return new Decision.Use(new Tool.Call("search", "find", Map.of("text", query, "cursor", "")));
        }
        if (request.observations().stream().anyMatch(o -> o.call().name().equals("inspect"))) {
            return new Decision.Ask("Check station access and select again");
        }
        if (resources.targets().size() != 1 || resources.targets().get(0).token().isBlank()) {
            return new Decision.Ask("Select a single station");
        }
        return new Decision.Use(new Tool.Call("measure", "inspect",
                Map.of("ref", resources.targets().get(0).token())));
    }

    private static Harness configure(Sensors sensors) {
        var workspace = Workspace.builder().provider("sensors", binding -> sensors)
                .resource("operations", context -> {
                    var tools = context.resourceTools();
                    context.tool(tools.discoveryTool("find", "sensors"));
                    context.tool(tools.on("sensors", new Tool.Spec("inspect", "Get measurement",
                                    Map.of("ref", "Visible station token")),
                            call -> sensors.resolve(call.access(), call.ref()).isPresent(), sensors::inspect));
                    context.on(ResourceEvent.class, (role, event) ->
                            System.out.println(event.kind() + " (" + event.refs().size() + ")"));
                }).build();
        var reader = new Role("reader", "Cite a sensor measurement.", Set.of("find", "inspect"));
        return Harness.builder().workspace(workspace).decisions(SharedWorkspace::decide)
                .runtime((text, names) -> List.of(new HarnessRuntime.Stage(reader, text,
                        (request, finish) -> finish.citations().size() == 1
                                && finish.citations().get(0).tool().equals("inspect"))))
                .maxTurns(3).build();
    }

    private static void display(WorkspaceHandle handle, RunResult result, String station) {
        if (result.status() != RunResult.Status.COMPLETED) throw new AssertionError(result.status());
        var citation = result.citations().get(0);
        var opened = handle.resources().resolve(citation.ref()).orElseThrow();
        if (!opened.descriptor().name().equals(station)) throw new AssertionError("Wrong location");
        System.out.println(result.message() + " -> " + station + " " + opened.ref().revision().orElseThrow());
    }

    public static void main(String[] args) {
        var sensors = new Sensors(List.of(new Sample("a", "North", 21, "v7"), new Sample("b", "South", 28, "v4"),
                new Sample("private", "South restricted", 19, "v1")));
        var login = new Login("lab", Set.of("a", "b"));
        try (var handle = configure(sensors).openWorkspace(login.site(), login)) {
            var items = handle.resources().discover("sensors", new ResourceQuery("", 10)).items();
            if (items.size() != 2) throw new AssertionError("Unexpected UI visibility");
            var selected = items.get(0).ref();
            var focus = new WorkspaceFocus(Optional.of(selected), List.of(), List.of());
            try (var first = handle.conversation(); var second = handle.conversation()) {
                display(handle, first.prompt(new TaskRequest("Read this station", List.of(), focus)).result(), "North");
                display(handle, second.prompt("Find and read South").result(), "South");
            }
        }
    }
}
