package online.putl.harness.runtime.tool;

import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.Observation.Status;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/** Immutable registry. Hidden and unknown tools yield the same response. */
public final class ToolRegistry {
    private final ToolCatalog<Tool, AgentProfile> catalog;
    private final Predicate<Tool.Invocation> permitted;
    private final Map<String, String> targets;

    public ToolRegistry(List<Tool> tools) {
        this(tools, (spec, profile) -> true);
    }

    /** A repeatable availability check. Approval prompts belong in Tool.authorize, never here. */
    public ToolRegistry(List<Tool> tools, BiPredicate<Tool.Spec, AgentProfile> available) {
        Objects.requireNonNull(available);
        permitted = invocation -> true;
        targets = Map.of();
        catalog = new ToolCatalog<>(tools, t -> t.spec().name(),
                (tool, profile) -> profile.allowedTools().contains(tool.spec().name())
                        && available.test(tool.spec(), profile));
    }

    private ToolRegistry(ToolCatalog<Tool, AgentProfile> catalog, Predicate<Tool.Invocation> permitted,
                         Map<String, String> targets) {
        this.catalog = catalog;
        this.permitted = permitted;
        this.targets = targets;
    }

    /** Narrow dispatch by target or current scope. This check must not prompt the user. */
    public ToolRegistry guarding(Predicate<Tool.Invocation> check) {
        return new ToolRegistry(catalog, permitted.and(check), targets);
    }

    /** Bind host-only targets for one decision and check their current scope before other host policies. */
    public ToolRegistry forTurn(Map<String, String> targets, Predicate<Tool.Invocation> inScope) {
        return new ToolRegistry(catalog, inScope.and(permitted), Map.copyOf(targets));
    }

    public List<Tool.Spec> visible(AgentProfile profile) {
        return catalog.visible(profile).stream().map(Tool::spec).toList();
    }

    public Observation invoke(AgentProfile profile, int turn, long version, Tool.Call call,
                              BooleanSupplier cancelled) {
        return invoke(profile, turn, version, call, cancelled, new Tool.Attempt());
    }

    public Observation invoke(AgentProfile profile, int turn, long version, Tool.Call call,
                              BooleanSupplier cancelled, Tool.Attempt attempt) {
        return invoke(profile, turn, version, call, cancelled, attempt, ignored -> {});
    }

    /** Recheck the originating version after host authorization, before the handler can run. */
    public Observation invoke(AgentProfile profile, int turn, long version, Tool.Call call,
                              BooleanSupplier cancelled, Tool.Attempt attempt, LongConsumer checkVersion) {
        Objects.requireNonNull(attempt);
        Objects.requireNonNull(checkVersion);
        if (turn < 1 || version < 0) throw new IllegalArgumentException("Invalid turn");
        checkCancellation(cancelled);
        Tool tool = catalog.resolve(call.name(), profile).orElse(null);
        if (tool == null) {
            return denied(turn, version, call);
        }
        if (!tool.spec().parameters().keySet().equals(call.arguments().keySet())) {
            return new Observation(turn, version, call, Status.INVALID_ARGUMENTS, "Check required argument names");
        }
        var invocation = new Tool.Invocation(profile.role(), call, cancelled, Optional.ofNullable(targets.get(call.name())));
        if (!permitted.test(invocation)) return denied(turn, version, call);
        checkCancellation(cancelled);
        try {
            if (!tool.authorize().test(invocation)) return denied(turn, version, call);
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (RuntimeException failure) {
            return failed(turn, version, call);
        }
        checkCancellation(cancelled);
        // Approval may have waited for a user. Refresh the grant without asking twice.
        if (catalog.resolve(call.name(), profile).isEmpty() || !permitted.test(invocation)) {
            return denied(turn, version, call);
        }
        checkCancellation(cancelled);
        // A stale dispatch is a run conflict, not an observation of a failed tool.
        checkVersion.accept(version);
        try (attempt) {
            attempt.markStarted();
            var output = tool.handler() instanceof Tool.StreamingHandler streaming
                    ? streaming.stream(invocation, attempt::report)
                    : tool.handler().output(invocation);
            return new Observation(turn, version, call, Status.SUCCESS, output.text(), output.evidence());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Tool interrupted");
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (Exception failure) {
            return failed(turn, version, call);
        }
    }

    private static Observation failed(int turn, long version, Tool.Call call) {
        // Tool exceptions can contain paths, credentials or other private data.
        return new Observation(turn, version, call, Status.FAILED, "Tool failed");
    }

    private static void checkCancellation(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new CancellationException("Tool cancelled");
        }
    }

    private static Observation denied(int turn, long version, Tool.Call call) {
        return new Observation(turn, version, call, Status.DENIED, "Tool call denied");
    }
}
