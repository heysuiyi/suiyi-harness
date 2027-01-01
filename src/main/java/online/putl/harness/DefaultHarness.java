package online.putl.harness;

import online.putl.harness.agent.Skill;
import online.putl.harness.approval.*;
import online.putl.harness.config.*;
import online.putl.harness.core.*;
import online.putl.harness.resource.WorkspaceHandle;
import online.putl.harness.runtime.tool.*;

import java.util.*;

/** Immutable composition root. Only conversations own mutable run state. */
record DefaultHarness(Workspace workspace, boolean agent, List<Skill> skills, Map<String, Tool<?>> tools,
                      ApprovalRegistry approvals, Map<String, ReviewSpec<?>> reviews,
                      AgentRuntime runtime, ResolvedHarnessOptions options, List<ToolExecutionPolicy> policies) implements Harness {
    /** Immutable settings, independent of each run's remaining allowance. */
    public ResolvedHarnessOptions resolvedOptions() { return options; }

    /** The application filters this catalog and verifies the user's choice on every submission. */
    public List<ApprovalDescriptor> approvalModes() { return approvals.descriptors; }
    public Optional<String> defaultApprovalId() { return approvals.defaultId(); }

    public Conversation conversation(Object... inputs) {
        return conversation(ConversationStore.memory(), inputs);
    }

    public Conversation conversation(ConversationStore store, Object... inputs) {
        if (!workspace.providers().isEmpty()) throw new IllegalStateException("Use openWorkspace with a verified scope");
        return bind(null, () -> {}, store, inputs);
    }

    /** The host must verify membership and supply its own trusted scope before opening. */
    public WorkspaceHandle openWorkspace(String workspaceId, Object verifiedScope) {
        return new OpenWorkspace(this::bind, workspaceId, verifiedScope, workspace.providers());
    }

    private DefaultConversation bind(ResourceDirectory directory, Runnable release, ConversationStore store, Object[] inputs) {
        var context = new WorkspaceContext(List.of(inputs), tools, reviews, directory);
        return OwnedResources.open(() -> {
            policies.forEach(policy -> context.guard(policy::permits));
            workspace.prepare(context);
            var state = agent ? new SessionSkills() : null;
            if (!skills.isEmpty()) {
                context.resource(SessionSkills.class, state);
                context.contribute(state::contribute);
            }
            context.initialize(options.context().maxContextUnits(), approvals);
            if (!skills.isEmpty()) state.resolve(skills, context.toolNames());
            return new DefaultConversation(context, runtime, release, state, approvals, store);
        }, context::close);
    }

    /** A one-shot run never retains the temporary workspace. */
    public RunCall run(String text, Object... inputs) { return run(new TaskRequest(text), inputs); }

    public RunCall run(TaskRequest task, Object... inputs) {
        Objects.requireNonNull(task);
        var bindings = inputs.clone();
        return new RunCall(call -> {
            if (!workspace.providers().isEmpty()) throw new IllegalStateException("Use openWorkspace with a verified scope");
            try (var conversation = bind(null, () -> {}, ConversationStore.memory(), bindings)) {
                return conversation.submit(task, call);
            }
        });
    }

    @Override public String toString() { return "DefaultHarness[tools=" + tools.size() + "]"; }
}
