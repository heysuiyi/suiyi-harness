package online.putl.example.coding;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ProjectTest {
    @TempDir Path temp;
    Path root;
    Project project;
    final Secrets secrets = new Secrets("fake-credential-for-test");

    @BeforeEach void setUp() throws Exception {
        root = Files.createDirectory(temp.resolve("project"));
        project = new Project(root, secrets);
    }

    @Test void exactEditRejectsAmbiguityCancellationAndStalePreviews() throws Exception {
        var path = root.resolve("a.txt");
        var change = project.create("a.txt", "one\r\ntwo two");
        project.apply(change, () -> false);
        assertFalse(project.apply(change, () -> false));
        assertThrows(IOException.class, () -> project.edit("a.txt", "two", "three"));
        assertThrows(IOException.class, () -> project.edit("a.txt", "missing", "three"));
        var edit = project.edit("a.txt", "one", "第一行");
        assertThrows(CancellationException.class, () -> project.apply(edit, () -> true));
        assertEquals(change.after(), Files.readString(path));
        project.apply(edit, () -> false);
        assertEquals("第一行\r\ntwo two", Files.readString(path));
        Files.writeString(path, "Edited by someone else");
        assertFalse(project.apply(edit, () -> false));
        assertEquals("Edited by someone else", Files.readString(path));
    }

    @Test void fileToolsRestrictContentPathsAndVolume() throws Exception {
        Files.writeString(root.resolve(".env"), "private");
        Files.writeString(root.resolve("config.yaml"), "fake-credential-for-test");
        Files.writeString(root.resolve("long"), "a".repeat(12_100));
        Files.writeString(root.resolve("binary"), "needle\0");
        Files.writeString(root.resolve("unbounded"), "a".repeat(262_145));
        Files.writeString(Files.createDirectories(root.resolve("dir")).resolve("text"), "needle\nneedle.*");
        for (var path : new String[]{"../outside", "dir/../../outside", ".env", "x:extra", "/etc/passwd",
                "dir\\..\\x", root.resolve("long").toString(), "config.yaml", "binary", "unbounded"})
            assertThrows(IOException.class, () -> project.read(path, 0), path);
        assertThrows(IOException.class, () -> project.create("../outside", "x"));
        assertEquals("a".repeat(100), project.read("long", 12_000));
        assertTrue(project.read("long", 0).endsWith("[truncated, next offset=12000]"));
        assertFalse(project.list(".", 0).contains(".env"));
        assertEquals("dir/text:2: needle.*\n", project.search(".", "needle.*", false, 0, () -> false));
        assertEquals("No matches", project.search(".", "fake", false, 0, () -> false));
    }

    @Test void fileResultsProvideUsableOffsetsAndKeepPrivateDirectoriesHidden() throws Exception {
        Files.writeString(root.resolve("notes.txt"), "a".repeat(11_999) + "🐈tail");
        assertTrue(project.read("notes.txt", 0).endsWith("next offset=11999]"));
        assertEquals("🐈tail", project.read("notes.txt", 11_999));
        Files.writeString(root.resolve("Root.java"), "item\n".repeat(201));
        Files.writeString(Files.createDirectory(root.resolve("code")).resolve("Main.java"), "main");
        Files.writeString(Files.createDirectory(root.resolve(".pi")).resolve("Hidden.java"), "item");
        String page = project.search(".", "item", false, 0, () -> false);
        assertTrue(page.endsWith("next offset=200]"));
        assertEquals("Root.java:201: item\n", project.search(".", "item", false, 200, () -> false));
        assertEquals(java.util.List.of("Root.java", "code/Main.java"),
                project.search(".", "**/*.java", true, 0, () -> false).lines().sorted().toList());
        assertEquals("code/Main.java\n", project.search("code", "*.java", true, 0, () -> false));
        assertEquals("notes.txt", project.list(".", 2));
        assertThrows(IOException.class, () -> project.read(".pi/Hidden.java", 0));
    }

    @Test void linkedFilesAndDirectoriesCannotBeReadOrWritten() throws Exception {
        Path outside = Files.createDirectory(temp.resolve("other"));
        Path file = Files.writeString(outside.resolve("text"), "needle");
        Path link = root.resolve("dir");
        if (System.getProperty("os.name").startsWith("Windows")) {
            // Directory junctions exercise Windows reparse points without elevated symlink privileges.
            var mklink = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", "project\\dir", "other")
                    .directory(temp.toFile()).redirectErrorStream(true).start();
            assumeTrue(mklink.waitFor() == 0, "Cannot create directory junction on this host");
        } else {
            Files.createSymbolicLink(link, outside);
            Files.createSymbolicLink(root.resolve("text"), file);
            assertThrows(IOException.class, () -> project.read("text", 0));
        }
        try {
            assertThrows(IOException.class, () -> project.read("dir/text", 0));
            assertThrows(IOException.class, () -> project.create("dir/test", "change"));
            assertEquals("No matches", project.search(".", "needle", false, 0, () -> false));
            assertEquals("", project.list(".", 0));
        } finally {
            Files.delete(link);
        }
    }

    @Test void shellHasNoSecretEnvironmentAndBoundsOutputAndTime() throws Exception {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        var shell = new Shell(project, Duration.ofSeconds(5), secrets);
        String result = shell.run(windows ? "set" : "env", () -> false).text();
        assertFalse(result.contains("API_KEY"));
        assertFalse(result.lines().anyMatch(line -> line.startsWith("HOME=")));
        assertTrue(shell.run("echo hello", () -> false).text().contains("hello"));
        assertThrows(CancellationException.class, () -> shell.run("echo hello", () -> true));
        var verbose = windows ? "for /l %i in (1,1,2000) do @echo 123456789" : "yes 123456789 | head -n 2000";
        var output = shell.run(verbose, () -> false).text();
        assertTrue(output.endsWith("[truncated]"));
        assertTrue(output.length() < 12100);
        var wait = windows ? "for /l %i in (1,1,100000000) do @rem" : "sleep 15";
        var shortShell = new Shell(project, Duration.ofMillis(100), secrets);
        assertEquals(new Shell.Result(false, "Command timed out"), shortShell.run(wait, () -> false));
        var checks = new AtomicInteger();
        assertThrows(CancellationException.class, () -> shell.run(wait, () -> checks.getAndIncrement() > 0));
    }
}
