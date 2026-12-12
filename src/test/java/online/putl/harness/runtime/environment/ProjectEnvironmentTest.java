package online.putl.harness.runtime.environment;

import online.putl.harness.AgentRuntime;
import online.putl.harness.ContextAssembler;
import online.putl.harness.Role;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.core.RunResult;
import online.putl.harness.identity.AgentProfile;
import online.putl.harness.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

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

    @Test void filtersBeforeReadingAndAppliesOneByteLimitInDirectoryOrder() throws IOException {
        var child = Files.createDirectory(root.resolve("child"));
        Files.writeString(root.resolve("RULES"), "a");
        Files.writeString(root.resolve("EXTRA"), "b");
        Files.writeString(child.resolve("RULES"), "c");
        Files.writeString(child.resolve("EXTRA"), "d");
        Files.write(root.resolve("OTHER"), new byte[] {(byte) 0xff});
        var role = new Role("reader", "inspect", Set.of(), Set.of());
        var enabled = new AtomicBoolean(true);
        var base = new ProjectEnvironment(root, child, "RULES", 4);
        var env = base.withRoleRules("EXTRA", r -> enabled.get() && r.id().equals("reader"))
                .withRoleRules("OTHER", r -> false);
        assertEquals(List.of("a", "b", "c", "d"),
                env.inspect(role).instructions().stream().map(Environment.Instruction::text).toList());
        assertThrows(IllegalStateException.class, env::inspect);
        assertThrows(IllegalArgumentException.class, () -> env.withRoleRules("RULES", r -> true));
        assertThrows(IllegalArgumentException.class, () -> env.withRoleRules("../RULES", r -> true));
        Files.writeString(child.resolve("EXTRA"), "dd");
        assertThrows(IllegalStateException.class, () -> env.inspect(role));
        enabled.set(false);
        assertEquals(base.inspect(), env.inspect(role));
    }

    @Test void boundRoleSelectsMandatoryInstructionsBeforeModelBudgeting() throws IOException {
        Files.writeString(root.resolve("RULES"), "common");
        Files.writeString(root.resolve("EXTRA"), "private");
        var env = new ProjectEnvironment(root, root, "RULES", 32)
                .withRoleRules("EXTRA", r -> r.id().equals("processor"));
        var reader = new AgentProfile(new Role("reader", "inspect", Set.of(), Set.of()), Set.of());
        var processor = new AgentProfile(new Role("processor", "process", Set.of(), Set.of()), Set.of());
        var tools = new ToolRegistry(List.of());
        var runtime = new AgentRuntime(new Workspace("goal", "project", Map.of()),
                new ContextAssembler(7, b -> 1, List.of()));
        var result = runtime.agent(reader, env, tools, r -> {
            assertEquals("common", r.messages().get(1).text());
            assertFalse(r.context().toString().contains("private"));
            return new Decision.Finish("ok");
        }).run("inspect", 1);
        assertEquals(RunResult.Status.COMPLETED, result.status());
        var blocked = runtime.agent(processor, env, tools, r -> fail()).run("inspect", 1);
        assertEquals(RunResult.Status.CONTEXT_LIMIT, blocked.status());
        assertTrue(blocked.trace().isEmpty());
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
