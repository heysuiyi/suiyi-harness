package online.putl.harness;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/** Rebuilds a bounded model view from a role-filtered snapshot every turn. */
public final class ContextAssembler {
    public enum Kind { INSTRUCTION, TASK, DATA }

    public record Block(Kind kind, String source, String text, int priority, boolean required) {
        public Block {
            if (kind == null || source.isBlank() || text == null) throw new IllegalArgumentException("Invalid block");
        }

        public static Block data(String source, String text, int priority, boolean required) {
            return new Block(Kind.DATA, source, text, priority, required);
        }
    }

    public record Context(long version, String roleId, List<Block> blocks, List<String> omitted, int cost) {
        public Context {
            blocks = List.copyOf(blocks);
            omitted = List.copyOf(omitted);
        }
    }

    @FunctionalInterface
    public interface Contributor {
        List<Block> contribute(Workspace.Snapshot visible, Role role, String task);
    }

    private final int budget;
    private final ToIntFunction<Block> measure;
    private final List<Contributor> contributors;

    /** Contributors select and render data. Only the host supplies instructions. */
    public ContextAssembler(int budget, ToIntFunction<Block> measure, List<Contributor> contributors) {
        if (budget <= 0) throw new IllegalArgumentException("Invalid budget");
        this.budget = budget;
        this.measure = Objects.requireNonNull(measure);
        this.contributors = List.copyOf(contributors);
    }

    /** Include one artifact if readable. Missing required input stops the turn. */
    public static Contributor artifact(String key, int priority, boolean required) {
        return artifact(key, priority, required, value -> true);
    }

    /**
     * Require the full visible value on every turn. A mismatch stops preparation with
     * ConcurrentModificationException before any model request for that turn.
     */
    public static Contributor checkedArtifact(String key, Predicate<String> matches) {
        if (key.isBlank()) throw new IllegalArgumentException("Empty artifact key");
        return artifact(key, 0, true, Objects.requireNonNull(matches));
    }

    private static Contributor artifact(String key, int priority, boolean required, Predicate<String> matches) {
        return (view, role, task) -> {
            String value = view.artifacts().get(key);
            if (value == null) {
                if (required) throw new IllegalStateException("Required artifact unavailable: " + key);
                return List.of();
            }
            if (!matches.test(value)) throw new ConcurrentModificationException("Artifact no longer matches");
            return List.of(Block.data(key, value, priority, required));
        };
    }

    public static final class BudgetExceeded extends IllegalStateException {
        public BudgetExceeded(String source) {
            super("Budget exceeded at " + source);
        }
    }

    Context assemble(Workspace.Snapshot view, Role role, String task) {
        return assemble(view, role, task, List.of(), List.of());
    }

    Context assemble(Workspace.Snapshot view, Role role, String task, List<Block> rules, List<Block> inputs) {
        if (task.isBlank()) throw new IllegalArgumentException("Empty task");
        var candidates = new ArrayList<Block>();
        candidates.add(new Block(Kind.INSTRUCTION, "project", view.rules(), 0, true));
        candidates.addAll(rules);
        candidates.addAll(List.of(
                new Block(Kind.INSTRUCTION, "role", role.instructions(), 0, true),
                new Block(Kind.TASK, "goal", view.goal(), 0, true),
                new Block(Kind.TASK, "task", task, 0, true)));
        var data = new ArrayList<>(inputs);
        for (var contributor : contributors) {
            for (var block : contributor.contribute(view, role, task)) {
                if (block.kind() != Kind.DATA) throw new IllegalArgumentException("Expected data");
                if ((!inputs.isEmpty() || !rules.isEmpty()) && block.source().startsWith("@")) {
                    throw new IllegalArgumentException("Reserved runtime source: " + block.source());
                }
                data.add(block);
            }
        }
        data.sort(Comparator.comparing(Block::required).thenComparingInt(Block::priority).reversed());
        candidates.addAll(data);

        Set<String> sources = new HashSet<>();
        var included = new ArrayList<Block>();
        var omitted = new ArrayList<String>();
        int used = 0;
        for (var block : candidates) {
            if (!sources.add(block.source())) throw new IllegalArgumentException("Duplicate source: " + block.source());
            int cost = measure.applyAsInt(block);
            if (cost < 0) throw new IllegalArgumentException("Negative block cost");
            if (cost > budget - used) {
                if (block.required()) throw new BudgetExceeded(block.source());
                omitted.add(block.source());
            } else {
                included.add(block);
                used += cost;
            }
        }
        return new Context(view.version(), role.id(), included, omitted, used);
    }
}
