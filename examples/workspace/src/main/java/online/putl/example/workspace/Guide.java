package online.putl.example.workspace;

import online.putl.harness.*;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelRequest;
import online.putl.harness.core.RunResult;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** One authorized reader. Each submission receives its own event channel and session. */
final class Guide implements AutoCloseable {
    record Reply(RunResult.Status status, String message, int turns, List<Manual.Section> choices,
                 List<Manual.Section> citations, List<ResourceEvent.Kind> activity) {}

    private static final class Activity {
        final List<ResourceEvent> events = new ArrayList<>();
    }

    private final Manual manual;
    private final WorkspaceHandle space;

    Guide(Manual manual, Manual.Reader reader) {
        this.manual = manual;
        var workspace = Workspace.builder().provider(Manual.PROVIDER, binding -> manual)
                .resource("operations", c -> {
                    var activity = c.input(Activity.class);
                    c.on(ResourceEvent.class, (actor, event) -> activity.events.add(event));
                    var tools = c.resourceTools();
                    c.tool(tools.discoveryTool("find", Manual.PROVIDER, ResourceQuery.MAX_LIMIT));
                    c.tool(tools.on(Manual.PROVIDER, new Tool.Spec("read", "摘录章节", Map.of("ref", "章节代号")),
                            call -> call.access().scope(Manual.Reader.class).files().contains(call.ref().id().key()),
                            call -> {
                                var actual = manual.read(call);
                                return call.observed(actual.ref(), actual.excerpt());
                            }));
                }).build();
        var role = new Role("reader", "摘录原文并附上来源。匹配多个章节时请用户选择。", Set.of("find", "read"));
        var harness = Harness.builder().workspace(workspace).model(Guide::decide).maxTurns(3)
                .runtime((text, names) -> List.of(new HarnessRuntime.Stage(role, text,
                        (request, finish) -> finish.citations().size() == 1
                                && finish.citations().get(0).tool().equals("read")
                                && request.sourceText("excerpt").filter(finish.answer()::equals).isPresent())))
                .build();
        space = harness.openWorkspace(Manual.SPACE, reader);
    }

    List<Manual.Section> browse() {
        var ui = space.resources();
        return ui.discover(Manual.PROVIDER, new ResourceQuery("", ResourceQuery.MAX_LIMIT)).items()
                .stream().map(item -> manual.open(ui, item.ref())).toList();
    }

    Manual.Section open(String key) { return manual.permitted(space.resources(), key); }

    Reply ask(String text, String selection) {
        if (text.isBlank() || text.length() > 300) throw new IllegalArgumentException("Invalid request");
        boolean search = text.strip().matches("(?s)^(查找|搜索|找一下).*");
        var focus = selection.isEmpty() || search ? WorkspaceFocus.EMPTY
                : new WorkspaceFocus(Optional.of(open(selection).ref()), List.of(), List.of());
        var activity = new Activity();
        try (var session = space.openSession(activity)) {
            var result = session.run(new TaskRequest(text.strip(), List.of(), focus));
            var choices = result.status() == RunResult.Status.NEEDS_INPUT
                    ? activity.events.stream().filter(e -> e.kind() == ResourceEvent.Kind.DISCOVERED)
                    .flatMap(e -> e.refs().stream()).map(ref -> manual.open(space.resources(), ref)).toList()
                    : List.<Manual.Section>of();
            var citations = result.citations().stream().map(c -> manual.open(space.resources(), c.ref())).toList();
            return new Reply(result.status(), result.message(), result.trace().size(), choices, citations,
                    activity.events.stream().map(ResourceEvent::kind).toList());
        }
    }

    // Deterministic adapter. Only the budgeted request is available here.
    private static Decision decide(ModelRequest request) {
        if (request.observations().stream().anyMatch(o -> o.status() != Observation.Status.SUCCESS)) {
            return new Decision.Ask("无法读取，请重新选择一个可用章节。");
        }
        var content = request.sourceText("excerpt");
        if (content.isPresent()) {
            return new Decision.Finish(content.get()).citing(request.resources().sources().get("excerpt"));
        }
        var targets = request.resources().targets();
        if (request.turn() == 1 && targets.isEmpty()) {
            var task = request.messages().stream().filter(b -> b.kind() == ContextAssembler.Kind.TASK)
                    .findFirst().orElseThrow().text();
            var term = task.replaceFirst("^(查找|搜索|找一下)\\s*", "").strip();
            if (term.isBlank() || term.contains("这里") || term.equals("摘录选中章节")) {
                return new Decision.Ask("请先选中一个章节，或输入要查找的标题关键词。");
            }
            return new Decision.Use(new Tool.Call("lookup", "find", Map.of("text", term, "cursor", "")));
        }
        if (targets.isEmpty()) return new Decision.Ask("没有匹配的标题，请换一个关键词。");
        if (targets.size() > 1) return new Decision.Ask("找到多个章节，请选择要读的一个。");
        return new Decision.Use(new Tool.Call("excerpt", "read", Map.of("ref", targets.get(0).token())));
    }

    @Override public void close() { space.close(); }
}
