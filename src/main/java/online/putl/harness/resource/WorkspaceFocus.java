package online.putl.harness.resource;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** The host chooses which focus to submit. Open tabs alone never trigger access. */
public record WorkspaceFocus(Optional<ResourceRef> active, List<ResourceRef> selected, List<ResourceRef> opened) {
    public static final WorkspaceFocus EMPTY = new WorkspaceFocus(Optional.empty(), List.of(), List.of());

    public WorkspaceFocus {
        Objects.requireNonNull(active);
        selected = List.copyOf(selected);
        opened = List.copyOf(opened);
    }
}
