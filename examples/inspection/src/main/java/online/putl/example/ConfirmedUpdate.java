package online.putl.example;

import online.putl.harness.Communication;
import online.putl.harness.Harness;
import online.putl.harness.HarnessRuntime;
import online.putl.harness.Role;
import online.putl.harness.TaskRequest;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.tool.Tool;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** In-memory host transaction example. A real application persists proposals and receipts atomically. */
public final class ConfirmedUpdate {
    private static final ResourceId DEVICE = new ResourceId("devices", "42");
    private static final ResourceRef TARGET = new ResourceRef("lab", DEVICE);

    record Proposal(String actor, ResourceRef original, int limit, Instant expires) {}
    record Receipt(int version, int limit) {}

    static final class Store implements ResourceProvider {
        private final Map<String, Proposal> pending = new HashMap<>();
        private final Map<String, Receipt> receipts = new HashMap<>();
        private Receipt current = new Receipt(1, 30);

        private ResourceRef ref() {
            return new ResourceRef("lab", DEVICE, Optional.of("v" + current.version()), Optional.empty());
        }

        private boolean permitted(String actor, ResourceRef target) {
            return actor.equals("owner") && target.workspaceId().equals("lab") && target.id().equals(DEVICE);
        }

        @Override public synchronized Optional<Resource> resolve(ResourceAccess access, ResourceRef target) {
            if (!permitted(access.scope(String.class), target)) return Optional.empty();
            if (target.selector().isPresent() || target.revision().isPresent() && !target.equals(ref())) {
                throw new ResourceConflictException();
            }
            return Optional.of(new Resource(ref(), new ResourceDescriptor("device", "North", "Limit " + current.limit())));
        }

        synchronized String propose(ResourceCall call) {
            var actor = call.access().scope(String.class);
            if (!permitted(actor, call.ref()) || !ref().equals(call.ref())) throw new SecurityException();
            int limit = Integer.parseInt(call.invocation().call().arguments().get("limit"));
            if (limit < 0 || limit > 100) throw new IllegalArgumentException("Out of range");
            var key = UUID.randomUUID().toString();
            pending.put(key, new Proposal(actor, call.ref(), limit, Instant.now().plusSeconds(300)));
            return key;
        }

        synchronized Receipt confirm(String actor, String key) {
            var proposal = pending.get(key);
            if (proposal == null || !actor.equals(proposal.actor()) || !permitted(actor, proposal.original())) {
                throw new SecurityException();
            }
            if (receipts.containsKey(key)) return receipts.get(key);
            if (!proposal.expires().isAfter(Instant.now()) || !ref().equals(proposal.original())) {
                throw new ResourceConflictException();
            }
            current = new Receipt(current.version() + 1, proposal.limit());
            receipts.put(key, current);
            return current;
        }
    }

    static final class Channel implements Communication {
        final AtomicBoolean cancelled = new AtomicBoolean();
        @Override public boolean cancelled() { return cancelled.get(); }
    }

    private static Harness configure(Store store) {
        var workspace = Workspace.builder().provider("devices", binding -> store)
                .resource("proposal", c -> {
                    var channel = c.input(0, Channel.class);
                    c.communication(channel);
                    var spec = new Tool.Spec("propose", "Propose a limit change",
                            Map.of("ref", "visible device", "limit", "integer between 0 and 100"));
                    c.tool(c.resourceTools().on("devices", spec, call -> call.invocation().role().id().equals("operator"),
                            call -> {
                                var key = store.propose(call);
                                if (c.input(1, Boolean.class)) channel.cancelled.set(true);
                                return Tool.Result.pause(key);
                            }));
                }).build();
        var operator = new Role("operator", "Request approval before changes", Set.of("propose"));
        return Harness.builder().workspace(workspace).runtime(HarnessRuntime.sequence(operator))
                .decisions(r -> new Decision.Use(new Tool.Call("p", "propose", Map.of(
                        "ref", r.resources().targets().get(0).token(), "limit", "35")))).build();
    }

    public static void main(String[] args) {
        var store = new Store();
        var task = new TaskRequest("Set limit to 35", List.of(TARGET), WorkspaceFocus.EMPTY);
        try (var h = configure(store).openWorkspace("lab", "owner")) {
            try (var s = h.conversation(new Channel(), true)) {
                var cancelled = s.prompt(task).result();
                if (cancelled.status() != RunResult.Status.CANCELLED) throw new AssertionError(cancelled.status());
                var key = cancelled.pauseReference().orElseThrow();
                if (store.pending.remove(key) == null || !store.receipts.isEmpty()) throw new AssertionError();
            }
            try (var s = h.conversation(new Channel(), false)) {
                var result = s.prompt(task).result();
                if (result.status() != RunResult.Status.NEEDS_INPUT) throw new AssertionError(result.status());
                var key = result.pauseReference().orElseThrow();
                var proposal = store.pending.get(key);
                System.out.println("Pending " + proposal.original().revision().orElseThrow() + " -> " + proposal.limit());
                var first = store.confirm("owner", key);
                var repeated = store.confirm("owner", key);
                if (!first.equals(repeated) || first.version() != 2 || store.receipts.size() != 1) throw new AssertionError();
                System.out.println("Two confirmations, one write: " + repeated);
            }
        }
    }
}
