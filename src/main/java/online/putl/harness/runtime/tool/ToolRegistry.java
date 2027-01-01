package online.putl.harness.runtime.tool;

import online.putl.harness.Role;
import online.putl.harness.runtime.observation.Observation.Status;
import online.putl.harness.runtime.observation.Observation;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.*;

/** Immutable registry. Hidden and unknown tools yield the same response. */
public final class ToolRegistry {
    private final Map<String, Tool<?>> tools;
    private final Predicate<Tool.Invocation> permitted;
    private final Map<String, String> targets;

    public static void register(Map<String, Tool<?>> tools, Tool<?> tool) {
        String name = tool.spec().name();
        if (tools.putIfAbsent(name, tool) != null) throw new IllegalStateException("Duplicate tool: " + name);
    }

    public ToolRegistry(List<? extends Tool<?>> registrations) {
        var index = new TreeMap<String, Tool<?>>();
        registrations.forEach(tool -> register(index, tool));
        tools = Collections.unmodifiableMap(index);
        permitted = invocation -> true;
        targets = Map.of();
    }

    private ToolRegistry(Map<String, Tool<?>> tools, Map<String, String> targets, Predicate<Tool.Invocation> permitted) {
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
        if (tool != null && role.allowedTools().contains(call.name())
                && (tool.handler() instanceof Tool.Responder || tool.handler() instanceof Tool.Preparation<?>)) {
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
    public Prepared prepare(Role role, int turn, long version, Tool.Call call, BooleanSupplier cancelled,
                            Tool.Attempt attempt, LongConsumer checkVersion, UnaryOperator<Tool<?>> adapter) {
        Objects.requireNonNull(attempt);
        Objects.requireNonNull(checkVersion);
        return admit(role, turn, version, call, cancelled, attempt.input(), adapter).prepare(attempt, checkVersion);
    }

    /** An admitted call has a fixed input and target, but still needs a live grant at dispatch. */
    public final class Admission {
        private final Tool<?> tool;
        private final Object command;
        private final Tool.Invocation invocation;
        private final int turn;
        private final long version;
        private final Observation rejection;
        private final Exception failure;

        private Admission(Tool<?> tool, Tool.Invocation invocation, Object command, int turn, long version) {
            this.tool = tool;
            this.command = command;
            this.invocation = invocation;
            this.turn = turn;
            this.version = version;
            rejection = null;
            failure = null;
        }

        private Admission(Observation rejection, Exception failure) {
            this.rejection = rejection;
            this.failure = failure;
            tool = null;
            command = null;
            invocation = null;
            turn = rejection.turn();
            version = rejection.version();
        }

        public Optional<Observation> rejection() { return Optional.ofNullable(rejection); }
        public Optional<Exception> failure() { return Optional.ofNullable(failure); }
        /** Private input for the host review projection only. Never put it in an observation. */
        public Optional<Object> command() { return Optional.ofNullable(command); }
        public Tool.Invocation invocation() {
            if (rejection != null) throw new IllegalStateException("Rejected tool call");
            return invocation;
        }

        /** Refresh the dynamic grant without repeating an interactive or expensive authorization. */
        public boolean permitted() {
            return rejection == null && permitted.test(invocation);
        }

        public Prepared prepare(Tool.Attempt attempt, LongConsumer checkVersion) {
            if (rejection != null) {
                if (failure != null) attempt.failed(failure);
                return Prepared.rejected(rejection);
            }
            if (!permitted()) return denied(turn, version, invocation.call());
            return new Prepared(() -> execute(tool, invocation, turn, version, attempt, checkVersion), true);
        }
    }

    /** Validate once on the owner thread. No Attempt, progress receiver or worker is bound here. */
    public Admission admit(Role role, int turn, long version, Tool.Call call, BooleanSupplier cancelled,
                           Object input, UnaryOperator<Tool<?>> adapter) {
        if (turn < 1 || version < 0) throw new IllegalArgumentException("Invalid turn");
        checkCancellation(cancelled);
        var registered = tools.get(call.name());
        if (registered == null || !role.allowedTools().contains(call.name())) return refuse(turn, version, call);
        if (!registered.spec().accepts(call.jsonArguments())) {
            return new Admission(new Observation(turn, version, call, Status.INVALID_ARGUMENTS,
                    "Check required argument names"), null);
        }
        var tool = adapter.apply(registered).bind(input);
        if (tool == null) {
            return new Admission(new Observation(turn, version, call, Status.INVALID_ARGUMENTS, "Invalid tool input"), null);
        }
        var invocation = new Tool.Invocation(role, call, cancelled, Optional.ofNullable(targets.get(call.name())));
        if (!permitted.test(invocation)) return refuse(turn, version, call);
        checkCancellation(cancelled);
        try {
            if (!tool.authorize().test(invocation)) return refuse(turn, version, call);
            if (tool.handler() instanceof Tool.Preparation<?> factory) {
                checkCancellation(cancelled);
                var prepared = factory.resolve(tool.spec(), invocation);
                if (prepared.isEmpty()) return refuse(turn, version, call);
                input = prepared.get().command();
                tool = prepared.get().tool();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Tool preparation interrupted");
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (Exception failure) {
            return new Admission(failed(turn, version, call), failure);
        }
        checkCancellation(cancelled);
        return new Admission(tool, invocation, input, turn, version);
    }

    private Admission refuse(int turn, long version, Tool.Call call) {
        return new Admission(new Observation(turn, version, call, Status.DENIED, "Tool call denied"), null);
    }

    private static Observation execute(Tool<?> tool, Tool.Invocation invocation, int turn, long version,
                                       Tool.Attempt attempt, LongConsumer checkVersion) {
        Tool.Call call = invocation.call();
        checkCancellation(invocation.cancelled());
        checkVersion.accept(version);
        checkCancellation(invocation.cancelled());
        try (attempt) {
            return attempt.invoke(tool.handler(), invocation, turn, version);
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

    private static Prepared denied(int turn, long version, Tool.Call call) {
        return Prepared.rejected(new Observation(turn, version, call, Status.DENIED, "Tool call denied"));
    }
}
