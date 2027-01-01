package online.putl.example.workspace;

import online.putl.harness.*;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.resource.*;
import online.putl.harness.runtime.tool.Tool;

import java.util.*;
import java.util.concurrent.*;

/** An in-memory business transaction. The two sessions share only their host service. */
public final class ConcurrentEdits {
    static final ResourceId ARTICLE = new ResourceId("drafts", "article");
    record Edit(UUID key, String actor, ResourceRef target, int ruleVersion, String text) {}
    record Receipt(int version) {}
    record Applied(Edit command, Receipt receipt) {}

    static final class Store implements ResourceProvider {
        private final Map<UUID, Edit> proposals = new HashMap<>();
        private final Map<UUID, Applied> committed = new HashMap<>();
        private final Map<String, String> fields = new HashMap<>(Map.of("title", "Title", "body", "Body"));
        private int version = 1;
        private int rules = 1;
        private String note = "Background";

        private ResourceRef target(String field) {
            return new ResourceRef("project", ARTICLE, Optional.of("v" + version),
                    Optional.of(new Selector("field", field)));
        }

        private boolean allowed(String actor, ResourceRef ref) {
            return "editor".equals(actor) && "project".equals(ref.workspaceId()) && ARTICLE.equals(ref.id())
                    && ref.selector().filter(s -> s.kind().equals("field") && fields.containsKey(s.value())).isPresent();
        }

        @Override public synchronized Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
            if (!allowed(access.scope(String.class), ref)) return Optional.empty();
            var field = ref.selector().orElseThrow().value();
            var current = target(field);
            if (ref.revision().isPresent() && !ref.equals(current)) throw new ResourceConflictException();
            return Optional.of(new Resource(current, new ResourceDescriptor("field", field, "")));
        }

        // Host-created approval. Both fields share the document version. Background notes are independent.
        synchronized Edit propose(String field, String text) {
            if (!fields.containsKey(field)) throw new IllegalArgumentException("Unknown field");
            var edit = new Edit(UUID.randomUUID(), "editor", target(field), rules, text);
            proposals.put(edit.key(), edit);
            return edit;
        }

        synchronized void changeRules() { rules++; }
        synchronized void changeBackground() { note = "Updated background"; }
        synchronized String background() { return note; }

        // A client that lost its response can check the key without resubmitting the command.
        synchronized Optional<Receipt> receipt(String actor, UUID key) {
            var prior = committed.get(key);
            if (prior == null || !prior.command().actor().equals(actor)
                    || !allowed(actor, prior.command().target())) return Optional.empty();
            return Optional.of(prior.receipt());
        }

        // A production service must enforce the same conditions and key uniqueness in durable storage.
        synchronized Receipt commit(String actor, Edit edit) {
            if (!actor.equals(edit.actor()) || !allowed(actor, edit.target())) throw new SecurityException();
            var prior = committed.get(edit.key());
            if (prior != null) {
                if (!prior.command().equals(edit)) throw new SecurityException();
                return prior.receipt();
            }
            var field = edit.target().selector().orElseThrow().value();
            if (edit.target().revision().isEmpty()) throw new ResourceConflictException();
            if (!edit.equals(proposals.get(edit.key()))) throw new SecurityException();
            if (!target(field).equals(edit.target()) || edit.ruleVersion() != rules) throw new ResourceConflictException();
            fields.put(field, edit.text());
            var receipt = new Receipt(++version);
            committed.put(edit.key(), new Applied(edit, receipt));
            proposals.remove(edit.key());
            return receipt;
        }
    }

    private static Harness configure(Store store, CyclicBarrier ready) {
        var workspace = Workspace.builder().provider("drafts", b -> store).resource("apply", ctx -> {
            var edit = ctx.input(Edit.class);
            var spec = new Tool.Spec("apply", "Submit the bound edit", Map.of("ref", "target"));
            ctx.tool(ctx.resourceTools().on("drafts", spec, call -> call.ref().equals(edit.target()), call -> {
                // Force both sessions through preflight. Never hold a store lock while waiting.
                try {
                    ready.await(5, TimeUnit.SECONDS);
                    var receipt = store.commit(call.access().scope(String.class), edit);
                    return Tool.Result.complete(new Decision.Finish("Saved").withValue(receipt));
                } catch (ResourceConflictException stale) {
                    return Tool.Result.conflict("The approved revision is stale. No change was applied.");
                } catch (SecurityException denied) {
                    return Tool.Result.denied();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException();
                } catch (BrokenBarrierException | TimeoutException failure) {
                    throw new IllegalStateException(failure);
                }
            }));
        }).build();
        return Harness.builder().workspace(workspace).maxConflictReplans(0)
                .decisions(r -> new Decision.Use(new Tool.Call("submit", "apply",
                        Map.of("ref", r.resources().targets().get(0).token())))).build();
    }

    private static RunResult apply(WorkspaceHandle handle, Edit edit) {
        try (var session = handle.conversation(edit)) {
            return session.prompt(new TaskRequest("Apply", List.of(edit.target()), WorkspaceFocus.EMPTY)).result();
        }
    }

    static List<RunResult> race() throws Exception {
        var store = new Store();
        var title = store.propose("title", "New title");
        var body = store.propose("body", "New body");
        var pool = Executors.newFixedThreadPool(2);
        try (var handle = configure(store, new CyclicBarrier(2)).openWorkspace("project", "editor")) {
            var a = pool.submit(() -> apply(handle, title));
            var b = pool.submit(() -> apply(handle, body));
            return List.of(a.get(), b.get());
        } finally {
            pool.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        var results = race();
        for (var result : results) System.out.println(result.status() + " " + result.value(Receipt.class));
        if (results.stream().filter(r -> r.status() == RunResult.Status.COMPLETED).count() != 1
                || results.stream().noneMatch(r -> r.status() == RunResult.Status.CONFLICT)) {
            throw new AssertionError("Expected one commit and one conflict");
        }
    }
}
