package online.putl.harness.runtime.tool;

import online.putl.harness.Role;
import online.putl.harness.runtime.observation.Observation.Status;
import online.putl.harness.runtime.observation.Observation;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Immutable registry. Hidden and unknown tools yield the same response. */
public final class ToolRegistry {
    private final Map<String, Tool> tools;
    private final Predicate<Tool.Invocation> permitted;
    private final Map<String, String> targets;

    public static void register(Map<String, Tool> tools, Tool tool) {
        String name = tool.spec().name();
        if (tools.putIfAbsent(name, tool) != null) throw new IllegalStateException("Duplicate tool: " + name);
    }

    public ToolRegistry(List<Tool> registrations) {
        var index = new TreeMap<String, Tool>();
        registrations.forEach(tool -> register(index, tool));
        tools = Collections.unmodifiableMap(index);
        permitted = invocation -> true;
        targets = Map.of();
    }

    private ToolRegistry(Map<String, Tool> tools, Map<String, String> targets, Predicate<Tool.Invocation> permitted) {
        this.tools = tools;
        this.targets = Map.copyOf(targets);
        this.permitted = permitted;
    }

    /** Pin the targets once. Recheck the current business scope on both sides of approval. */
    public ToolRegistry forTurn(Map<String, String> targets, Predicate<Tool.Invocation> check) {
        return new ToolRegistry(tools, targets, permitted.and(check));
    }

    public Set<String> names() { return tools.keySet(); }

    public ExecutionMode mode(String name) { return tools.get(name).mode(); }

    public List<Tool.Spec> visible(Role role) {
        return tools.values().stream().map(Tool::spec).filter(t -> role.allowedTools().contains(t.name())).toList();
    }

    /** Direct callers must supply an Attempt to collect terminal tool responses. */
    public Observation invoke(Role role, int turn, long version, Tool.Call call,
                              BooleanSupplier cancelled) {
        var tool = tools.get(call.name());
        if (tool != null && role.allowedTools().contains(call.name()) && tool.handler() instanceof Tool.Responder) {
            throw new IllegalArgumentException("A responding tool requires an explicit attempt");
        }
        return invoke(role, turn, version, call, cancelled, new Tool.Attempt());
    }

    public Observation invoke(Role role, int turn, long version, Tool.Call call,
                              BooleanSupplier cancelled, Tool.Attempt attempt) {
        return invoke(role, turn, version, call, cancelled, attempt, ignored -> {});
    }

    /** Recheck the originating version after host authorization, before the handler can run. */
    public Observation invoke(Role role, int turn, long version, Tool.Call call,
                              BooleanSupplier cancelled, Tool.Attempt attempt, LongConsumer checkVersion) {
        return prepare(role, turn, version, call, cancelled, attempt, checkVersion, UnaryOperator.identity()).work().get();
    }

    /** Outcomes known at admission never need a worker. */
    public record Prepared(Supplier<Observation> work, boolean authorized) {
        private static Prepared rejected(Observation observation) {
            return new Prepared(() -> observation, false);
        }
    }

    /** Authorize synchronously. The returned work belongs to this attempt only. */
    public Prepared prepare(Role role, int turn, long version, Tool.Call call,
                                         BooleanSupplier cancelled, Tool.Attempt attempt,
                                         LongConsumer checkVersion, UnaryOperator<Tool> adapter) {
        Objects.requireNonNull(attempt);
        Objects.requireNonNull(checkVersion);
        if (turn < 1 || version < 0) throw new IllegalArgumentException("Invalid turn");
        checkCancellation(cancelled);
        Tool tool = tools.get(call.name());
        if (tool == null || !role.allowedTools().contains(call.name())) {
            return Prepared.rejected(denied(turn, version, call));
        }
        if (!tool.spec().parameters().keySet().equals(call.arguments().keySet())) {
            return Prepared.rejected(new Observation(turn, version, call, Status.INVALID_ARGUMENTS, "Check required argument names"));
        }
        tool = adapter.apply(tool);
        if (tool.handler() instanceof Tool.Binding<?> binding) {
            tool = binding.bind(tool, attempt.input());
        } else if (attempt.input() != null) {
            tool = null;
        }
        if (tool == null) {
            return Prepared.rejected(new Observation(turn, version, call, Status.INVALID_ARGUMENTS, "Invalid tool input"));
        }
        var invocation = new Tool.Invocation(role, call, cancelled, Optional.ofNullable(targets.get(call.name())));
        if (!permitted.test(invocation)) return Prepared.rejected(denied(turn, version, call));
        checkCancellation(cancelled);
        try {
            if (!tool.authorize().test(invocation)) return Prepared.rejected(denied(turn, version, call));
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (RuntimeException failure) {
            attempt.failed(failure);
            return Prepared.rejected(failed(turn, version, call));
        }
        checkCancellation(cancelled);
        // Approval may have waited for a user. Refresh the grant without asking twice.
        if (!permitted.test(invocation)) {
            return Prepared.rejected(denied(turn, version, call));
        }
        var authorized = tool;
        return new Prepared(() -> execute(authorized, invocation, turn, version, attempt, checkVersion), true);
    }

    private static Observation execute(Tool tool, Tool.Invocation invocation, int turn, long version,
                                       Tool.Attempt attempt, LongConsumer checkVersion) {
        Tool.Call call = invocation.call();
        checkCancellation(invocation.cancelled());
        checkVersion.accept(version);
        checkCancellation(invocation.cancelled());
        try (attempt) {
            attempt.markStarted();
            Observation.Output output;
            var status = Status.SUCCESS;
            if (tool.handler() instanceof Tool.Responder responder) {
                var result = responder.respond(invocation, attempt::report);
                output = result.output();
                status = result.status();
                attempt.returned(result);
            } else {
                output = tool.handler() instanceof Tool.StreamingHandler streaming
                        ? streaming.stream(invocation, attempt::report)
                        : tool.handler().output(invocation);
            }
            return new Observation(turn, version, call, status, output.text(), output.evidence());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Tool interrupted");
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (Exception failure) {
            attempt.failed(failure);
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
