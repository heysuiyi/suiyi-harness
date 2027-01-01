package online.putl.example.coding;

import online.putl.harness.agent.Skill;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.FileVisitResult.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Local UTF-8 tools for a trusted checkout. Reject links even when they point back inside. */
final class Project {
    private static final int MAX_FILE = 256 * 1024;
    private static final int MAX_OUTPUT = 12_000;
    private static final Set<String> SKIP = Set.of("target", "node_modules", "build", "dist", "vendor");
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)\\..*|.*(?:credentials|secret|password|id_rsa|id_ed25519).*|.*\\.(pem|key|p12|pfx|jks|keystore)");
    private final Path root;
    private final Secrets secrets;

    Project(Path root, Secrets secrets) throws IOException {
        this.root = root.toRealPath();
        this.secrets = secrets;
        if (!Files.isDirectory(this.root)) throw new IOException("Expected a project directory");
    }

    Path root() { return root; }

    private static boolean excluded(String name) {
        return PRIVATE.matcher(name).matches() || name.endsWith(" ") || name.endsWith(".")
                || name.contains(":") || name.contains("\\") || name.contains("~")
                || name.chars().anyMatch(Character::isISOControl);
    }

    private Path resolve(String path) throws IOException {
        if (path.equals(".")) return root;
        if (path.isBlank() || Path.of(path).isAbsolute()) throw new IOException("Expected a relative path");
        Path current = root;
        for (String part : path.split("/", -1)) {
            if (part.isBlank() || excluded(part)) throw new IOException("Disallowed path");
            current = current.resolve(part);
            if (Files.exists(current, NOFOLLOW_LINKS)) {
                var attrs = Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (!allowed(current, attrs)) throw new IOException("Disallowed file type");
            }
        }
        return current;
    }

    private boolean allowed(Path file, BasicFileAttributes attrs) throws IOException {
        return !excluded(file.getFileName().toString()) && ordinary(file, attrs);
    }

    private boolean ordinary(Path file, BasicFileAttributes attrs) throws IOException {
        if (attrs.isSymbolicLink() || attrs.isOther()) return false;
        // Windows directory junctions can be reported as ordinary directories by BasicFileAttributes.
        if (file.getFileSystem().getSeparator().equals("\\")
                && ((int) Files.getAttribute(file, "dos:attributes", NOFOLLOW_LINKS) & 0x400) != 0) return false;
        return (attrs.isDirectory() || attrs.isRegularFile()) && file.toRealPath().startsWith(root);
    }

    private String readFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("Expected a regular file");
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_FILE + 1);
            if (bytes.length > MAX_FILE) throw new IOException("File too large");
            String text = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (text.indexOf('\0') >= 0) throw new IOException("Binary file");
            return secrets.check(text);
        }
    }

    String instructions() throws IOException {
        Path path = resolve("AGENTS.md");
        return Files.notExists(path, NOFOLLOW_LINKS) ? "" : page(readFile(path), 0, false);
    }

    // Only this host-selected directory is trusted. File tools still cannot traverse .pi.
    List<Skill> skills(Consumer<String> warning) throws IOException {
        Path pi = root.resolve(".pi"), catalog = pi.resolve("skills");
        for (var dir : List.of(pi, catalog)) {
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS) ||
                    !ordinary(dir, Files.readAttributes(dir, BasicFileAttributes.class, NOFOLLOW_LINKS))) return List.of();
        }
        var skills = new ArrayList<Skill>();
        try (var dirs = Files.list(catalog)) {
            for (var dir : dirs.limit(256).sorted().toList()) {
                String name = dir.getFileName().toString();
                if (!name.matches("[a-z][a-z0-9-]{0,63}")) continue;
                try {
                    if (!Files.isDirectory(dir, NOFOLLOW_LINKS)
                            || !allowed(dir, Files.readAttributes(dir, BasicFileAttributes.class, NOFOLLOW_LINKS))) continue;
                    Path file = dir.resolve("SKILL.md");
                    if (!allowed(file, Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS))) continue;
                    var skill = Skill.parse(name, readFile(file));
                    if (skill.description().length() > 512 || skill.instructions().length() > MAX_OUTPUT)
                        throw new IllegalArgumentException();
                    skills.add(skill);
                    if (skills.size() == 32) break;
                } catch (IOException | IllegalArgumentException invalid) {
                    warning.accept("Skipped a malformed, sensitive or unavailable project skill");
                }
            }
        }
        return List.copyOf(skills);
    }

    String read(String path, int offset) throws IOException {
        return page(readFile(resolve(path)), offset, true);
    }

    private static String page(String content, int offset, boolean more) throws IOException {
        if (offset < 0 || offset > content.length() || offset < content.length()
                && Character.isLowSurrogate(content.charAt(offset))) throw new IOException("Invalid offset");
        if (content.length() - offset <= MAX_OUTPUT) return content.substring(offset);
        int end = offset + MAX_OUTPUT;
        if (Character.isHighSurrogate(content.charAt(end - 1))) end--;
        return content.substring(offset, end) + (more ? next(end) : "\n[truncated]");
    }

    private static String next(int offset) { return "\n[truncated, next offset=" + offset + "]"; }

    String list(String path, int offset) throws IOException {
        var dir = resolve(path);
        try (var files = Files.list(dir)) {
            var candidates = files.limit(5001).toList();
            var lines = candidates.stream().limit(5000).filter(file -> {
                try {
                    return allowed(file, Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS));
                } catch (IOException ignored) { return false; }
            }).map(file -> file.getFileName() + (Files.isDirectory(file, NOFOLLOW_LINKS) ? "/" : ""))
                    .sorted().toList();
            var results = new Results(offset);
            for (var line : lines) if (!results.add(line)) break;
            if (candidates.size() > 5000) results.limit();
            return secrets.check(results.text.toString().stripTrailing());
        }
    }

    private static final class Results {
        final StringBuilder text = new StringBuilder();
        final int offset;
        int index;

        Results(int offset) {
            if (offset < 0) throw new IllegalArgumentException("Negative result offset");
            this.offset = offset;
        }

        boolean add(String line) {
            if (index++ < offset) return true;
            if (line.length() >= MAX_OUTPUT) line = "[path too long]";
            if (text.length() + line.length() >= MAX_OUTPUT || index - offset > 200) {
                text.append(next(index - 1));
                return false;
            }
            text.append(line).append('\n');
            return true;
        }

        void limit() { text.append("[scan limit reached, narrow the path]"); }
    }

    String search(String path, String query, boolean names, int offset, BooleanSupplier cancelled) throws IOException {
        if (query.isBlank()) throw new IOException("Expected a search string");
        Path start = resolve(path);
        PathMatcher matcher = names ? glob(query) : null;
        var results = new Results(offset);
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            int visited;
            long bytes;
            private FileVisitResult check() {
                if (cancelled.getAsBoolean()) return TERMINATE;
                if (++visited > 5000 || bytes > 32L * 1024 * 1024) {
                    results.limit();
                    return TERMINATE;
                }
                return CONTINUE;
            }

            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (check() == TERMINATE) return TERMINATE;
                if (dir.equals(root)) return CONTINUE;
                return !allowed(dir, attrs) || SKIP.contains(dir.getFileName().toString()) ? SKIP_SUBTREE : CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (check() == TERMINATE) return TERMINATE;
                if (!attrs.isRegularFile() || !allowed(file, attrs)) return CONTINUE;
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (matcher != null) {
                    var candidate = query.contains("/") ? start.relativize(file) : file.getFileName();
                    return !matcher.matches(candidate) || results.add(relative) ? CONTINUE : TERMINATE;
                }
                if (attrs.size() > MAX_FILE) return CONTINUE;
                bytes += attrs.size();
                String text;
                try { text = readFile(file); }
                catch (IOException skipped) { return CONTINUE; }
                int number = 0;
                for (var line : (Iterable<String>) text.lines()::iterator) {
                    number++;
                    int found = line.indexOf(query);
                    if (found < 0) continue;
                    int left = Math.max(0, found - 150), right = Math.min(line.length(), left + 400);
                    String excerpt = (left > 0 ? "…" : "") + line.substring(left, right)
                            + (right < line.length() ? "…" : "");
                    if (!results.add(relative + ":" + number + ": " + excerpt)) return TERMINATE;
                }
                return CONTINUE;
            }
        });
        return results.text.isEmpty() ? "No matches" : secrets.check(results.text.toString());
    }

    private PathMatcher glob(String pattern) throws IOException {
        if (pattern.length() > 160 || !pattern.matches("[\\p{L}\\p{N}._ /?*-]+")
                || pattern.chars().filter(c -> c == '*').count() > 4) throw new IOException("Invalid file glob");
        var matcher = root.getFileSystem().getPathMatcher("glob:" + pattern);
        if (!pattern.startsWith("**/")) return matcher;
        var atRoot = root.getFileSystem().getPathMatcher("glob:" + pattern.substring(3));
        return file -> matcher.matches(file) || atRoot.matches(file);
    }

    /** A preview and its guarded mutation always refer to the same preimage. */
    record Change(String path, String before, String after, String preview) {}

    Change create(String path, String content) throws IOException {
        Path target = resolve(path);
        if (!Files.notExists(target, NOFOLLOW_LINKS) || !Files.isDirectory(target.getParent()))
            throw new IOException("Expected a new file in an existing directory");
        validate(content);
        return new Change(path, null, content, "Create " + path + "\n" + content);
    }

    Change edit(String path, String oldText, String newText) throws IOException {
        var before = readFile(resolve(path));
        int index = before.indexOf(oldText);
        if (oldText.isEmpty() || index < 0 || index != before.lastIndexOf(oldText))
            throw new IOException("Expected exactly one match");
        var after = before.substring(0, index) + newText + before.substring(index + oldText.length());
        validate(after);
        return new Change(path, before, after, "Edit " + path + "\nRemove:\n" + oldText + "\nInsert:\n" + newText);
    }

    private void validate(String content) throws IOException {
        if (content.indexOf('\0') >= 0 || content.getBytes(UTF_8).length > MAX_FILE)
            throw new IOException("Expected UTF-8 text up to 256 KiB");
        secrets.check(content);
    }

    boolean apply(Change change, BooleanSupplier cancelled) throws IOException {
        Path file = resolve(change.path());
        if (cancelled.getAsBoolean()) throw new CancellationException();
        if (change.before() == null) {
            try { Files.writeString(file, change.after(), StandardOpenOption.CREATE_NEW); }
            catch (FileAlreadyExistsException conflict) { return false; }
        } else {
            if (Files.notExists(file, NOFOLLOW_LINKS)) return false;
            Path tmp = Files.createTempFile(file.getParent(), ".assistant-", ".tmp");
            try {
                Files.writeString(tmp, change.after(), NOFOLLOW_LINKS);
                if (Files.getFileAttributeView(file, PosixFileAttributeView.class, NOFOLLOW_LINKS) != null)
                    Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(file, NOFOLLOW_LINKS));
                if (!readFile(resolve(change.path())).equals(change.before())) return false;
                if (cancelled.getAsBoolean()) throw new CancellationException();
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        return true;
    }
}
