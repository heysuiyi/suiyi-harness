package online.putl.harness.runtime.environment;

import online.putl.harness.Role;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Loads explicitly trusted rule files per directory, from the project root to the working
 * directory. The byte limit is cumulative across the hierarchy. The host must control the
 * tree and its writers. These path checks are not a sandbox against concurrent renames.
 */
public final class ProjectEnvironment implements Environment {
    private record RuleFile(String name, Predicate<Role> applies) {
        RuleFile {
            if (name.isBlank() || name.equals(".") || name.equals("..")
                    || name.contains("/") || name.contains("\\") || name.contains(":")) {
                throw new IllegalArgumentException("Expected a single rule file name");
            }
            Objects.requireNonNull(applies);
        }
    }

    private final Path root;
    private final Path directory;
    private final List<RuleFile> files;
    private final int maxBytes;

    /** A relative directory is resolved against root. Missing rule files are optional. */
    public ProjectEnvironment(Path root, Path directory, String instructionFile, int maxBytes) {
        this(root, directory, List.of(new RuleFile(instructionFile, role -> true)), maxBytes);
    }

    private ProjectEnvironment(Path root, Path directory, List<RuleFile> files, int maxBytes) {
        this.root = root.toAbsolutePath().normalize();
        this.directory = this.root.resolve(directory).normalize();
        if (!this.directory.startsWith(this.root)) throw new IllegalArgumentException("Outside project root");
        if (maxBytes <= 0) throw new IllegalArgumentException("Expected positive rule byte limit");
        this.files = List.copyOf(files);
        this.maxBytes = maxBytes;
    }

    /** Add an explicitly trusted source. The common file always comes first in each directory. */
    public ProjectEnvironment withRoleRules(String fileName, Predicate<Role> applies) {
        var extra = new RuleFile(fileName, applies);
        if (files.stream().anyMatch(f -> root.resolve(f.name()).equals(root.resolve(fileName)))) {
            throw new IllegalArgumentException("Duplicate rule file");
        }
        var extended = new ArrayList<>(files);
        extended.add(extra);
        return new ProjectEnvironment(root, directory, extended, maxBytes);
    }

    @Override
    public Snapshot inspect() {
        if (files.size() > 1) throw new IllegalStateException("Role required for scoped rules");
        return load(files);
    }

    @Override
    public Snapshot inspect(Role role) {
        Objects.requireNonNull(role);
        return load(files.stream().filter(f -> f.applies().test(role)).toList());
    }

    private Snapshot load(List<RuleFile> active) {
        var rules = new ArrayList<Instruction>();
        try {
            Path current = root;
            int remaining = readRules(current, active, maxBytes, rules);
            while (!current.equals(directory)) {
                current = current.resolve(directory.getName(current.getNameCount()));
                remaining = readRules(current, active, remaining, rules);
            }
            return new Snapshot(relativeName(directory), Map.of(), rules);
        } catch (IOException error) {
            throw new UncheckedIOException("Could not inspect project rules", error);
        }
    }

    private int readRules(Path folder, List<RuleFile> active, int remaining, List<Instruction> rules) throws IOException {
        var dir = Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!dir.isDirectory() || dir.isSymbolicLink() || dir.isOther()) {
            throw new SecurityException("Expected a plain project directory: " + relativeName(folder));
        }

        for (var source : active) {
            remaining = readFile(folder.resolve(source.name()), remaining, rules);
        }
        return remaining;
    }

    private int readFile(Path file, int remaining, List<Instruction> rules) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return remaining;
        }
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()) {
            throw new SecurityException("Expected a regular rule file: " + relativeName(file));
        }
        if (attributes.size() > remaining) throw new IllegalStateException("Project rule byte limit exceeded");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(remaining);
            if (input.read() != -1) throw new IllegalStateException("Project rule byte limit exceeded");
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (!text.isBlank()) rules.add(new Instruction(relativeName(file), text));
            return remaining - bytes.length;
        }
    }

    private String relativeName(Path path) {
        String name = root.relativize(path).toString();
        return name.isEmpty() ? "." : name.replace(path.getFileSystem().getSeparator(), "/");
    }
}
