package online.putl.harness.runtime.tool;

import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.observation.Observation.Status;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Immutable registry. Hidden and unknown tools yield the same response. */
public final class ToolRegistry {
    private final Map<String, Tool> tools;

    public ToolRegistry(List<Tool> tools) {
        this.tools = tools.stream().collect(Collectors.toUnmodifiableMap(t -> t.spec().name(), Function.identity()));
    }

    public List<Tool.Spec> visible(AgentProfile profile) {
        return profile.allowedTools().stream().sorted().map(tools::get).filter(Objects::nonNull)
                .map(Tool::spec).toList();
    }

    public Observation invoke(AgentProfile profile, int turn, long version, Tool.Call call,
                              BooleanSupplier cancelled) {
        if (turn < 1 || version < 0) throw new IllegalArgumentException("Invalid turn");
        checkCancellation(cancelled);
        Tool tool = tools.get(call.name());
        if (tool == null || !profile.allowedTools().contains(call.name())) {
            return denied(turn, version, call);
        }
        if (!tool.spec().parameters().keySet().equals(call.arguments().keySet())) {
            return new Observation(turn, version, call, Status.INVALID_ARGUMENTS, "Check required argument names");
        }
        var invocation = new Tool.Invocation(profile.role(), call, cancelled);
        try {
            if (!tool.authorize().test(invocation)) return denied(turn, version, call);
            checkCancellation(cancelled);
            String text = tool.handler().execute(invocation);
            return new Observation(turn, version, call, Status.SUCCESS, text);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Tool interrupted");
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (Exception failure) {
            // Tool exceptions can contain paths, credentials or other private data.
            return new Observation(turn, version, call, Status.FAILED, "Tool failed");
        }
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
