package online.putl.harness;

import online.putl.harness.resource.ResourceRef;
import online.putl.harness.resource.WorkspaceFocus;

import java.util.List;
import java.util.Objects;

/** Immutable submission. Explicit attachments take precedence over selection and the active object. */
public record TaskRequest(String text, List<ResourceRef> references, WorkspaceFocus focus, boolean independent) {
    public TaskRequest {
        if (text.isBlank()) throw new IllegalArgumentException("Empty task");
        references = List.copyOf(references);
        Objects.requireNonNull(focus);
    }

    public TaskRequest(String text, List<ResourceRef> references, WorkspaceFocus focus) {
        this(text, references, focus, false);
    }

    /** Start a task without borrowing history or focus from earlier prompts. */
    public static TaskRequest independent(String text) {
        return new TaskRequest(text, List.of(), WorkspaceFocus.EMPTY, true);
    }

    public TaskRequest(String text) {
        this(text, List.of(), WorkspaceFocus.EMPTY);
    }

    public List<ResourceRef> targets() {
        var requested = references.isEmpty() ? focus.selected() : references;
        if (requested.isEmpty()) return focus.active().map(List::of).orElseGet(List::of);
        return requested.size() == 1 ? requested : requested.stream().distinct().toList();
    }
}
