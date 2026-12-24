package online.putl.harness;

import online.putl.harness.resource.ResourceRef;
import online.putl.harness.resource.WorkspaceFocus;

import java.util.List;
import java.util.Objects;

/** Immutable submission. Explicit attachments take precedence over selection and the active object. */
public record TaskRequest(String text, List<ResourceRef> references, WorkspaceFocus focus) {
    public TaskRequest {
        if (text.isBlank()) throw new IllegalArgumentException("Empty task");
        references = List.copyOf(references);
        Objects.requireNonNull(focus);
    }

    public TaskRequest(String text) {
        this(text, List.of(), WorkspaceFocus.EMPTY);
    }

    public List<ResourceRef> targets() {
        if (!references.isEmpty()) return references.stream().distinct().toList();
        if (!focus.selected().isEmpty()) return focus.selected().stream().distinct().toList();
        return focus.active().stream().toList();
    }
}
