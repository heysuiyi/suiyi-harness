package online.putl.harness;

import java.util.*;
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
        List<Block> contribute(ArtifactStore.Snapshot visible, Role role, String task);
    }

    private final int budget;
    private final ToIntFunction<Block> measure;
    private final List<Contributor> contributors;
    private final Set<String> replaceableReads;

    /** Contributors select and render data. Only the host supplies instructions. */
    public ContextAssembler(int budget, ToIntFunction<Block> measure, List<Contributor> contributors) {
        this(budget, measure, contributors, Set.of());
    }

    private ContextAssembler(int budget, ToIntFunction<Block> measure, List<Contributor> contributors,
                             Set<String> replaceableReads) {
        if (budget <= 0) throw new IllegalArgumentException("Invalid budget");
        this.budget = budget;
        this.measure = Objects.requireNonNull(measure);
        this.contributors = List.copyOf(contributors);
        this.replaceableReads = Set.copyOf(replaceableReads);
    }

    /** Opt in only for readers whose older exchanges can be replaced by a covering read. */
    public ContextAssembler omittingCoveredReads(Set<String> tools) {
        return new ContextAssembler(budget, measure, contributors, tools);
    }

    boolean canReplaceRead(String tool) { return replaceableReads.contains(tool); }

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
        @java.io.Serial private static final long serialVersionUID = 7060721392834265013L;

        public BudgetExceeded(String source) { super("Budget exceeded at " + source); }
    }

    /** A candidate is one indivisible budget unit, including all results of a batch. */
    Context assemble(ArtifactStore.Snapshot view, Role role, String task, List<Block> rules,
                     List<List<Block>> data, Predicate<List<Block>> selectIfFits) {
        if (task.isBlank()) throw new IllegalArgumentException("Empty task");
        var candidates = new ArrayList<List<Block>>();
        rules.forEach(rule -> candidates.add(List.of(rule)));
        if (!role.instructions().isBlank()) {
            candidates.add(List.of(new Block(Kind.INSTRUCTION, "role", role.instructions(), 0, true)));
        }
        candidates.add(List.of(new Block(Kind.TASK, "task", task, 0, true)));
        int fixed = candidates.size();
        candidates.addAll(data);
        for (var contributor : contributors) {
            for (var block : contributor.contribute(view, role, task)) {
                if (block.kind() != Kind.DATA) throw new IllegalArgumentException("Expected data");
                if (block.source().startsWith("@")) {
                    throw new IllegalArgumentException("Reserved runtime source: " + block.source());
                }
                candidates.add(List.of(block));
            }
        }
        var priority = Comparator.comparing(Block::required).thenComparingInt(Block::priority).reversed();
        candidates.subList(fixed, candidates.size()).sort(Comparator.comparing(group -> group.get(0), priority));

        Set<String> sources = new HashSet<>();
        var included = new ArrayList<Block>();
        var omitted = new ArrayList<String>();
        int used = 0;
        for (var group : candidates) {
            var first = group.get(0);
            long cost = 0;
            for (var block : group) {
                if (!sources.add(block.source())) throw new IllegalArgumentException("Duplicate source: " + block.source());
                int size = measure.applyAsInt(block);
                if (size < 0) throw new IllegalArgumentException("Negative block cost");
                cost += size;
            }
            boolean fits = cost <= budget - used;
            if (!fits && first.required()) throw new BudgetExceeded(first.source());
            if (fits && (selectIfFits.test(group) || first.required())) {
                included.addAll(group);
                used += (int) cost;
            } else {
                group.forEach(block -> omitted.add(block.source()));
            }
        }
        return new Context(view.version(), role.id(), included, omitted, used);
    }
}
