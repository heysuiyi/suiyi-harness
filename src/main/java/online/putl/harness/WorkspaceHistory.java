package online.putl.harness;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import online.putl.harness.ConversationEntry.Custom;
import online.putl.harness.ConversationEntry.MessageEntry;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.core.port.TurnCompletion;
import online.putl.harness.model.ToolDefinition;
import online.putl.harness.model.content.JsonObject;
import online.putl.harness.model.message.*;
import online.putl.harness.resource.ResourceRef;
import online.putl.harness.runtime.observation.Observation;

import java.util.*;

/**
 * Per-submission projection for a verified resource workspace. Only accepted segments with
 * known lineage may cross a prompt boundary. Raw entries remain available to the host.
 */
final class WorkspaceHistory implements TurnCompletion {
    static final String COMPLETION = "harness_finish";
    private static final String KEY = "workspace.accepted";
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new Jdk8Module());
    private static final TypeReference<Map<String, Object>> FIELDS = new TypeReference<>() {};

    private record Segment(int start, int end, String role, String workspace,
                           List<ResourceRef> focus, List<ResourceRef> sources, boolean replayable) {}

    private final StageResources resources;
    private final int start;
    private final List<Message> previous = new ArrayList<>();
    private final Set<ResourceRef> inheritedSources = new LinkedHashSet<>();
    private String summary;
    private List<ResourceRef> proposed;

    WorkspaceHistory(StageResources resources, ConversationStore.Snapshot snapshot, int first, boolean independent) {
        this.resources = resources;
        this.start = first;
        if (independent) return;
        var segments = new ArrayList<Segment>();
        int position = 0;
        int taskStart = 0;
        for (var entry : snapshot.branch()) {
            if (entry.content() instanceof MessageEntry item) {
                if (item.independent()) {
                    taskStart = position;
                    segments.clear();
                }
                position++;
            }
            if (entry.content() instanceof Custom item && KEY.equals(item.type())) {
                var segment = MAPPER.convertValue(item.data().values(), Segment.class);
                if (segment.start() < taskStart || segment.start() >= segment.end() || segment.end() != position) {
                    throw new IllegalStateException("Invalid workspace history range");
                }
                if (segment.role().equals(resources.roleId()) && segment.workspace().equals(resources.workspaceId())) {
                    segments.add(segment);
                }
            }
        }
        if (segments.isEmpty()) return;
        resources.inherit(segments.get(segments.size() - 1).focus());
        var messages = snapshot.messages();
        var projection = snapshot.projection();
        int covered = taskStart;
        var summarySources = new LinkedHashSet<ResourceRef>();
        for (var segment : segments) {
            if (!segment.replayable() || !resources.permitsHistory(segment.sources())) continue;
            if (segment.start() < projection.offset() && segment.start() == covered) {
                covered = Math.min(segment.end(), projection.offset());
                summarySources.addAll(segment.sources());
            }
            if (segment.end() <= projection.offset()) continue;
            int from = Math.max(segment.start(), projection.offset());
            if (addDialogue(messages.subList(from, segment.end()))) {
                inheritedSources.addAll(segment.sources());
            }
        }
        // An application summary can mention any part of the replaced prefix.
        if (covered == projection.offset() && covered > taskStart && projection.summary().isPresent()) {
            summary = projection.summary().get();
            inheritedSources.addAll(summarySources);
        }
    }

    /** One submitted segment may contain several prompts. Never pair a follow-up answer with the original task. */
    private boolean addDialogue(List<Message> messages) {
        int before = previous.size();
        int start = 0;
        for (int end = 1; end <= messages.size(); end++) {
            if (end < messages.size() && !(messages.get(end) instanceof UserMessage)) continue;
            int last = end - 1;
            boolean declared = messages.get(last) instanceof ToolResultMessage result
                    && !result.isError() && result.toolName().equals(COMPLETION);
            if (declared) last--;
            // Never reissue historical aliases, approval handles, provider signatures or control calls.
            if (last > start && messages.get(start) instanceof UserMessage question
                    && messages.get(last) instanceof AssistantMessage answer && !answer.text().isBlank()
                    && (answer.stopReason() == StopReason.STOP || declared && answer.stopReason() == StopReason.TOOL_USE)) {
                previous.add(question);
                previous.add(AssistantMessage.text(answer.text()));
            }
            start = end;
        }
        return before != previous.size();
    }

    List<Message> previous() { return List.copyOf(previous); }
    String summary() { return summary; }

    @Override public boolean reserved(String name) { return COMPLETION.equals(name); }

    @Override public Optional<ToolDefinition> declaration(TurnRequest request) {
        var ids = request.resources().sources().values();
        if (ids.isEmpty() || resources.explicitTarget()) return Optional.empty();
        return Optional.of(ToolDefinition.of(COMPLETION,
                "Optional: after writing the full answer as normal text, name the main subjects for follow-up. "
                + "Use only currently observed source tokens. Use [] to keep the previous subject. Call alone.",
                Map.of("type", "object", "properties", Map.of("subjects", Map.of("type", "array",
                        "items", Map.of("type", "string", "enum", List.copyOf(ids)))),
                        "required", List.of("subjects"), "additionalProperties", false)));
    }

    @Override public void discard() { proposed = null; }

    @Override public void propose(JsonObject arguments) {
        if (arguments.values().size() != 1 || !(arguments.get("subjects") instanceof List<?> ids)) return;
        var refs = new LinkedHashSet<ResourceRef>();
        for (var id : ids) {
            if (!(id instanceof String token)) return;
            var ref = resources.subject(token);
            if (ref.isEmpty() || !refs.add(ref.get())) return;
        }
        proposed = List.copyOf(refs);
    }

    Custom accepted(int end, List<Observation> history) {
        var targets = resources.pinnedTargets();
        var observed = resources.observedSubjects();
        var focus = targets;
        if (!resources.explicitTarget()) {
            if (proposed != null) {
                if (!proposed.isEmpty()) focus = proposed;
            } else if (targets.isEmpty() && observed.size() == 1) {
                focus = observed;
            }
        }
        var all = new LinkedHashSet<>(inheritedSources);
        all.addAll(targets);
        var exchanges = resources.snapshot().exchanges();
        boolean known = true;
        for (var result : history) {
            if (result.status() != Observation.Status.SUCCESS) continue;
            var exchange = exchanges.get(result.call().id());
            if (exchange == null) known = false;
            else all.addAll(exchange.refs());
        }
        var segment = new Segment(start, end, resources.roleId(), resources.workspaceId(),
                focus, List.copyOf(all), known);
        return new Custom(KEY, JsonObject.of(MAPPER.convertValue(segment, FIELDS)));
    }
}
