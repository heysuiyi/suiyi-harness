package online.putl.example.workspace;

import online.putl.harness.*;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.core.RunResult;
import online.putl.harness.module.WorkspaceModule;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;
import online.putl.harness.runtime.tool.ExecutionMode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/** One authorized reader. Each submission receives its own event channel and session. */
final class Guide implements AutoCloseable {
    private static final int MAX_SELECTION = 8;
    private static final HarnessOptions OPTIONS = HarnessOptions.builder()
            .runtime(r -> r.maxTurns(3))
            .tools(t -> t.maxCallsPerTurn(MAX_SELECTION).maxToolCalls(MAX_SELECTION + 1).maxConcurrency(4))
            .build();

    record Reply(RunResult.Status status, String message, int turns, List<Manual.Section> choices,
                 List<Manual.Section> citations, List<ResourceEvent.Kind> activity) {}

    private static final class Activity {
        final List<ResourceEvent> events = new ArrayList<>();
    }

    private final Manual manual;
    private final WorkspaceHandle space;

    Guide(Manual manual, Manual.Reader reader) {
        this.manual = manual;
        WorkspaceModule activity = w -> w.resource("activity", c -> {
            var log = c.input(Activity.class);
            c.on(ResourceEvent.class, (actor, event) -> log.events.add(event));
        });
        WorkspaceModule discovery = w -> w.resource("discovery", c ->
                c.tool(c.resourceTools().discoveryTool("find", Manual.PROVIDER, ResourceQuery.MAX_LIMIT)));
        WorkspaceModule reading = w -> w.resource("reading", c ->
                c.tool(c.resourceTools().on(Manual.PROVIDER, new Tool.Spec("read", "摘录章节", Map.of("ref", "章节代号")),
                        call -> call.access().scope(Manual.Reader.class).files().contains(call.ref().id().key()),
                        call -> {
                            var actual = manual.read(call);
                            return call.observed(actual.ref(), actual.excerpt());
                        }), ExecutionMode.PARALLEL));
        var workspace = Workspace.builder().provider(Manual.PROVIDER, binding -> manual)
                .install(activity).install(discovery).install(reading).build();
        var role = new Role("reader", "摘录原文并附上来源。匹配多个章节时请用户选择。", Set.of("find", "read"));
        var harness = Harness.builder().workspace(workspace).decisions(Guide::decide).options(OPTIONS)
                .runtime((text, names) -> List.of(new HarnessRuntime.Stage(role, text, Guide::accept)))
                .build();
        space = harness.openWorkspace(Manual.SPACE, reader);
    }

    List<Manual.Section> browse() {
        var ui = space.resources();
        return manual.open(ui, ui.discover(Manual.PROVIDER, new ResourceQuery("", ResourceQuery.MAX_LIMIT))
                .items().stream().map(Resource::ref).toList());
    }

    Manual.Section open(String key) { return manual.permitted(space.resources(), List.of(key)).get(0); }

    Reply ask(String text, String selection) {
        if (text.isBlank() || text.length() > 300) throw new IllegalArgumentException("Invalid request");
        boolean search = text.strip().matches("(?s)^(查找|搜索|找一下).*");
        var keys = selection.isEmpty() || search ? List.<String>of() : List.of(selection.split(",", -1));
        if (keys.size() > MAX_SELECTION || keys.stream().distinct().count() != keys.size()) {
            throw new IllegalArgumentException("Select up to " + MAX_SELECTION + " distinct sections");
        }
        var ui = space.resources();
        var refs = manual.permitted(ui, keys).stream().map(Manual.Section::ref).toList();
        var activity = new Activity();
        try (var session = space.conversation(activity)) {
            var result = session.prompt(new TaskRequest(text.strip(), refs, WorkspaceFocus.EMPTY)).result();
            var choices = result.status() == RunResult.Status.NEEDS_INPUT
                    ? manual.open(ui, activity.events.stream().filter(e -> e.kind() == ResourceEvent.Kind.DISCOVERED)
                    .flatMap(e -> e.refs().stream()).toList())
                    : List.<Manual.Section>of();
            var citations = manual.open(ui, result.citations().stream().map(Citation::ref).toList());
            return new Reply(result.status(), result.message(), result.trace().size(), choices, citations,
                    activity.events.stream().map(ResourceEvent::kind).toList());
        }
    }

    private static String answer(TurnRequest request) {
        var targets = request.resources().targets();
        var paragraphs = new ArrayList<String>();
        for (int i = 0; i < targets.size(); i++) {
            var text = request.sourceText("excerpt-" + i);
            if (text.isEmpty()) return "";
            String title = targets.size() == 1 ? "" : (i + 1) + ". " + targets.get(i).descriptor().name() + "\n";
            paragraphs.add(title + text.get());
        }
        return String.join("\n\n", paragraphs);
    }

    private static boolean accept(TurnRequest request, Decision.Finish finish) {
        return !finish.citations().isEmpty()
                && finish.citations().size() == request.resources().targets().size()
                && finish.citations().stream().allMatch(c -> c.tool().equals("read"))
                && !finish.answer().isBlank() && finish.answer().equals(answer(request));
    }

    // Deterministic adapter. Only the budgeted request is available here.
    private static Decision decide(TurnRequest request) {
        if (request.observations().stream().anyMatch(o -> o.status() != Observation.Status.SUCCESS)) {
            return new Decision.Ask("无法读取，请重新选择一个可用章节。");
        }
        var targets = request.resources().targets();
        if (request.observations().stream().anyMatch(o -> o.call().name().equals("read"))) {
            var content = answer(request);
            if (content.isBlank()) return new Decision.Ask("请缩小选择范围后再试。");
            var sources = IntStream.range(0, targets.size()).mapToObj(i -> request.resources().sources()
                    .get("excerpt-" + i)).toArray(String[]::new);
            return new Decision.Finish(content).citing(sources);
        }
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
        if (request.turn() > 1 && targets.size() > 1) return new Decision.Ask("找到多个章节，请选择要读的一个。");
        var calls = IntStream.range(0, targets.size()).mapToObj(i -> new Tool.Call("excerpt-" + i,
                "read", Map.of("ref", targets.get(i).token()))).toArray(Tool.Call[]::new);
        return calls.length == 1 ? new Decision.Use(calls[0]) : Decision.batch(calls);
    }

    @Override public void close() { space.close(); }
}
