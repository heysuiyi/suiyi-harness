package online.putl.harness.runtime.environment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.abort;

class ProjectEnvironmentTest {
    @TempDir Path root;

    @Test void readsOnlyApplicableRulesAndRefreshesEachTurn() throws IOException {
        Path child = Files.createDirectories(root.resolve("parent/child"));
        Files.writeString(root.resolve("RULES"), "global");
        Files.writeString(root.resolve("parent/RULES"), "local");
        Files.writeString(root.resolve("parent/ignore.txt"), "irrelevant");
        Files.writeString(Files.createDirectory(root.resolve("other")).resolve("RULES"), "unrelated");
        var env = new ProjectEnvironment(root, child, "RULES", 20);
        var first = env.inspect();
        assertEquals("parent/child", first.location());
        assertEquals(List.of(new Environment.Instruction("RULES", "global"),
                new Environment.Instruction("parent/RULES", "local")), first.instructions());
        Files.writeString(root.resolve("parent/RULES"), "updated");
        assertEquals("updated", env.inspect().instructions().get(1).text());
        assertEquals("local", first.instructions().get(1).text());
        assertThrows(UnsupportedOperationException.class, first.instructions()::clear);
    }

    @Test void acceptsEmptyEnvironmentAndAbsentRules() {
        assertEquals(new Environment.Snapshot("", Map.of(), List.of()), Environment.empty().inspect());
        assertEquals(new Environment.Snapshot(".", Map.of(), List.of()),
                new ProjectEnvironment(root, Path.of("."), "RULES", 10).inspect());
    }

    @Test void checksCumulativeBytesAndRejectsMalformedUtf8() throws IOException {
        Path child = Files.createDirectory(root.resolve("child"));
        Files.writeString(root.resolve("RULES"), "甲");
        Files.writeString(child.resolve("RULES"), "乙");
        var env = new ProjectEnvironment(root, Path.of("child"), "RULES", 6);
        assertEquals(2, env.inspect().instructions().size());
        assertThrows(IllegalStateException.class, () -> new ProjectEnvironment(root, child, "RULES", 5).inspect());
        Files.write(child.resolve("RULES"), new byte[] {(byte) 0xff});
        assertThrows(UncheckedIOException.class, env::inspect);
    }

    @Test void rejectsEscapesAndNonRegularFiles() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> new ProjectEnvironment(root, Path.of(".."), "RULES", 8));
        for (String file : List.of(".", "..", "../RULES", "a\\RULES", "/etc/README", "a:stream")) {
            assertThrows(IllegalArgumentException.class, () -> new ProjectEnvironment(root, root, file, 8));
        }
        Files.createDirectory(root.resolve("RULES"));
        assertThrows(SecurityException.class, () -> new ProjectEnvironment(root, root, "RULES", 8).inspect());
    }

    @Test void rejectsSymbolicLinksForBothDirectoriesAndRules() throws IOException {
        Path target = Files.createDirectory(root.resolve("target"));
        Path link = root.resolve("alias");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException unavailable) {
            abort("Symbolic links unavailable: " + unavailable.getMessage());
        }
        assertThrows(SecurityException.class, () -> new ProjectEnvironment(root, link, "RULES", 8).inspect());
        Files.createSymbolicLink(root.resolve("RULES"), Files.writeString(target.resolve("RULES"), "redirect"));
        assertThrows(SecurityException.class, () -> new ProjectEnvironment(root, root, "RULES", 8).inspect());
    }
}
