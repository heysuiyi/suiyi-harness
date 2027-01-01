package online.putl.harness;

import online.putl.harness.approval.*;
import online.putl.harness.client.Decision;
import online.putl.harness.client.TurnRequest;
import online.putl.harness.core.port.TurnRuntime;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.*;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import static online.putl.harness.approval.ApprovalDecision.*;
import static online.putl.harness.runtime.observation.Observation.Status.*;

/** Task-selected policy. Only a single decision owns the candidate bindings and review material. */
final class ToolReview {
    private static final String DIRECT_HINT = "本轮可用工具均无需逐次确认。";
    private final Approval policy;
    private final Map<String, ReviewSpec<?>> specs;
    private final Communication host;

    ToolReview(Approval policy, Map<String, ReviewSpec<?>> specs, Communication host) {
        this.policy = policy;
        this.specs = specs;
        this.host = host;
    }

    private ApprovalTool describe(Tool.Spec tool, ToolRegistry tools) {
        return new ApprovalTool(tool.name(), tool.description(), specs.get(tool.name()).risk(), tools.mode(tool.name()));
    }

    String instructions(List<Tool.Spec> visible, ToolRegistry tools, int available) {
        if (visible.isEmpty()) return "";
        if (policy == Approval.fullAccess()) return DIRECT_HINT;
        var groups = new LinkedHashMap<ApprovalHint, StringJoiner>();
        boolean batchable = false;
        for (var spec : visible) {
            var tool = describe(spec, tools);
            var hint = callback(() -> policy.describe(tool));
            groups.computeIfAbsent(hint, ignored -> new StringJoiner("、")).add(tool.name());
            batchable |= tool.mode() != ExecutionMode.SINGLE;
        }
        if (groups.size() == 1 && groups.containsKey(ApprovalHint.DIRECT)) return DIRECT_HINT;
        var lines = new StringJoiner("\n");
        groups.forEach((hint, names) -> lines.add(switch (hint) {
            case DIRECT -> "直接执行：" + names;
            case HUMAN -> "由用户确认：" + names;
            case REVIEW -> "由独立审核者判断：" + names;
            case CONDITIONAL -> "按参数判断：" + names;
        }));
        lines.add("请直接提出具体工具调用。运行时处理确认。");
        if (available > 1 && batchable) lines.add("本轮额度内，参数已齐、相互独立且无需独占的操作可以一并提出。");
        return lines.toString();
    }

    void check(WorkspaceTurn turn, TurnRequest request, List<Decision.Use> calls, Map<String, Tool.Spec> visible,
               TurnRuntime.Batch batch) {
        if (policy == Approval.fullAccess()) return;
        new Review(turn, request, batch, calls.size()).check(calls, visible);
    }

    /** Errors from a policy or store are not business denials or workspace version conflicts. */
    private static <T> T callback(Supplier<T> action) {
        try {
            return Objects.requireNonNull(action.get());
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException error) {
            throw new IllegalStateException("Approval callback failed", error);
        }
    }

    private record Candidate(Decision.Use use, ReviewSpec<?> spec, ResourceAdapters.Binding binding,
                             ToolRegistry.Admission admission) {
        // The registration pairs Tool<T> with ReviewSpec<? super T>. Admission has checked this
        // exact input against the tool's class before it reaches the heterogeneous candidate list.
        @SuppressWarnings("unchecked")
        ApprovalItem item(int index, ApprovalTool tool) {
            return ((ReviewSpec<Object>) spec).item(index, tool, admission.invocation(), admission.command().orElse(null));
        }
    }

    private final class Review {
        private final WorkspaceTurn turn;
        private final TurnRequest request;
        private final TurnRuntime.Batch batch;
        private final Candidate[] candidates;
        private final Observation.Status[] rejected;
        private final long version;

        Review(WorkspaceTurn turn, TurnRequest request, TurnRuntime.Batch batch, int size) {
            this.turn = turn;
            this.request = request;
            this.batch = batch;
            candidates = new Candidate[size];
            rejected = new Observation.Status[size];
            version = request.context().version();
        }

        private void checkActive() {
            if (batch.cancelled().getAsBoolean()) throw new CancellationException();
            turn.checkVersion(version);
        }

        void check(List<Decision.Use> calls, Map<String, Tool.Spec> visible) {
            for (int i = 0; i < calls.size(); i++) {
                checkActive();
                var use = calls.get(i);
                var name = use.call().name();
                if (!visible.containsKey(name)) {
                    deny(i, use);
                    continue;
                }
                var spec = specs.get(name);
                var input = use.data().value();
                var binding = new ResourceAdapters.Binding(turn.resources());
                var admission = turn.tools().admit(turn.role(), request.turn(), version, use.call(),
                        batch.cancelled(), input, binding::bind);
                if (admission.rejection().isPresent()) {
                    var observation = admission.rejection().orElseThrow();
                    reject(i, observation, admission.failure().orElse(null));
                    if (batch.stopOnFailure() && observation.status() == FAILED) return;
                    continue;
                }
                candidates[i] = new Candidate(use, spec, binding, admission);
            }
            var items = project(visible);
            if (items.isEmpty()) return;
            var review = new ApprovalRequest(items, batch.cancelled());
            checkActive();
            var answers = callback(() -> review.verify(policy.review(review)));
            checkActive();
            boolean waiting = false;
            for (var answer : answers) {
                int index = answer.index();
                if (answer.decision() == DENY) deny(index, calls.get(index));
                waiting |= answer.decision() == PENDING;
            }
            if (waiting) {
                handoff(answers);
                return;
            }
            for (var answer : answers) {
                if (answer.decision() == ALLOW) allow(answer.index());
            }
        }

        /** An earlier grant can disappear while a later position is being authorized. */
        private List<ApprovalItem> project(Map<String, Tool.Spec> visible) {
            var items = new ArrayList<ApprovalItem>();
            for (int i = 0; i < candidates.length; i++) {
                var candidate = candidates[i];
                if (candidate == null) continue;
                checkActive();
                if (!candidate.admission.permitted()) {
                    deny(i, candidate.use);
                    continue;
                }
                int index = i;
                var tool = describe(visible.get(candidate.use.call().name()), turn.tools());
                items.add(callback(() -> candidate.item(index, tool)));
            }
            return items;
        }

        private void deny(int index, Decision.Use use) {
            reject(index, new Observation(request.turn(), version, use.call(), DENIED, "Tool call denied"), null);
        }

        private void reject(int index, Observation observation, Exception failure) {
            rejected[index] = observation.status();
            batch.reject(index, observation, failure);
        }

        private void allow(int index) {
            var candidate = candidates[index];
            batch.allow(index, attempt -> {
                checkActive();
                var prepared = candidate.admission.prepare(attempt, turn::checkVersion);
                return turn.dispatch(candidate.use.call(), candidate.binding, prepared);
            });
        }

        private void handoff(List<ApprovalResult.Answer> answers) {
            var indexed = new ApprovalResult.Answer[candidates.length];
            var routes = new HashSet<Optional<String>>();
            for (var answer : answers) {
                indexed[answer.index()] = answer;
                if (answer.decision() == PENDING) routes.add(answer.channel());
            }
            if (routes.size() > 1) {
                batch.rejectBatch();
                return;
            }
            var items = new ArrayList<PendingBatch.Item>(candidates.length);
            for (int i = 0; i < candidates.length; i++) {
                if (rejected[i] != null) {
                    items.add(new PendingBatch.Item(new ApprovalResult.Answer(i, DENY), Optional.empty(),
                            Optional.of(rejected[i])));
                    continue;
                }
                var candidate = candidates[i];
                var input = candidate.admission.command().orElse(null);
                if (candidate.spec == SessionSkills.LOADER || !candidate.spec.canDefer(input)
                        || !candidate.binding.canDefer()) {
                    batch.rejectBatch();
                    return;
                }
                checkActive();
                if (!candidate.admission.permitted()) {
                    deny(i, candidate.use);
                    batch.defer(Optional.empty());
                    return;
                }
                var command = new PendingBatch.Command(candidate.use.call(), candidate.admission.invocation().target(),
                        candidate.binding.resource(), input);
                command.resource().ifPresent(ref -> turn.resources().deferred(command.call(), ref));
                items.add(new PendingBatch.Item(indexed[i], Optional.of(command), Optional.empty()));
            }
            var draft = new PendingBatch(items);
            checkActive();
            // Record the receipt first. The loop checks cancellation and version again after this returns.
            batch.defer(callback(() -> host.deferTools(draft)));
        }
    }
}
