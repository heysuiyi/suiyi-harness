package online.putl.harness;

import online.putl.harness.approval.*;

import java.util.*;

/** One immutable catalog per Harness. Neither the selected mode nor the current user is stored here. */
final class ApprovalRegistry {
    record Registration(String id, String name, String description, Approval implementation) {}

    private final Map<String, Approval> modes;
    final List<ApprovalDescriptor> descriptors;
    private final Optional<String> defaultId;

    ApprovalRegistry(List<Registration> registrations, List<String> defaults) {
        var index = new HashMap<String, Approval>();
        var options = new ArrayList<ApprovalDescriptor>();
        for (var item : registrations) {
            var option = new ApprovalDescriptor(item.id(), item.name(), item.description());
            var mode = item.implementation();
            if (mode == null || "full-access".equals(option.id()) && mode != Approval.fullAccess()
                    || index.putIfAbsent(option.id(), mode) != null) {
                throw new IllegalStateException("Invalid or duplicate approval mode: " + option.id());
            }
            options.add(option);
        }
        if (index.isEmpty() != defaults.isEmpty() || new HashSet<>(defaults).size() > 1) {
            throw new IllegalStateException("Specify one default approval mode");
        }
        if (!defaults.isEmpty()) {
            var mode = index.get(defaults.get(0));
            if (mode == null || mode == Approval.fullAccess()) {
                throw new IllegalStateException("Invalid default approval mode");
            }
        }
        modes = Map.copyOf(index);
        descriptors = List.copyOf(options);
        defaultId = defaults.stream().findFirst();
    }

    Optional<String> defaultId() { return defaultId; }
    boolean enabled() { return !modes.isEmpty(); }

    Approval resolve(String explicit) {
        return explicit == null ? defaultId.map(modes::get).orElse(null) : modes.get(explicit);
    }

    void validate(Set<String> tools, Map<String, ReviewSpec<?>> specs) {
        if (enabled() && !tools.equals(specs.keySet())) {
            throw new IllegalStateException("Each tool requires its own review specification");
        }
    }
}
