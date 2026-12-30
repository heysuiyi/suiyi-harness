package online.putl.harness.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SkillTest {
    @TempDir Path root;

    private Path resource(String id) throws Exception {
        return Files.createDirectories(root.resolve("skills").resolve(id)).resolve("SKILL.md");
    }

    // Each application gets its own classpath, independent of the thread context loader.
    private Skill load(String id) throws Exception {
        try (var loader = new URLClassLoader(new URL[]{root.toUri().toURL()}, getClass().getClassLoader())) {
            var anchor = Proxy.newProxyInstance(loader, new Class<?>[]{Runnable.class}, (p, m, a) -> null);
            return Skill.from(anchor.getClass(), id);
        }
    }

    @Test void definitionIsImmutableAndDoesNotPrintItsBody() {
        var tools = new HashSet<>(Set.of("search"));
        var skill = new Skill("fact-check", "核对陈述及其出处", "只引用已核验的事实。", tools);
        tools.clear();
        assertEquals(skill, Skill.from(getClass(), "fact-check"));
        assertFalse(skill.toString().contains(skill.instructions()));
        assertThrows(UnsupportedOperationException.class, () -> skill.requiredTools().clear());
        assertThrows(IllegalArgumentException.class, () -> new Skill("read", "info", "body", Set.of("a b")));
        assertThrows(IllegalArgumentException.class, () -> new Skill("read", "", "body", Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Skill("read", "info", " ", Set.of()));
    }

    @Test void utf8CrLfAndDelimitersInsideTheBodyArePreservedAsText() throws Exception {
        var path = resource("audit");
        Files.writeString(path, "---\r\nname: audit\r\ndescription: 核查: 证据\r\n"
                + "requires-tools: [search, read_draft]\r\n---\r\n正文\r\n---\r\nmore");
        var skill = load("audit");
        assertEquals(Set.of("search", "read_draft"), skill.requiredTools());
        assertEquals("核查: 证据", skill.description());
        assertEquals("正文\n---\nmore", skill.instructions());
        Files.writeString(path, "---\nname: audit\ndescription: info\n---\nnew");
        assertEquals(Set.of(), load("audit").requiredTools());
        assertNotEquals("new", skill.instructions());
    }

    @Test void rejectsAmbiguityTraversalAndInvalidEncoding() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> load("../missing"));
        assertThrows(IllegalArgumentException.class, () -> load("missing"));
        Files.writeString(resource("fact-check"), "---\nname: fact-check\ndescription: local\n---\nlocal");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> load("fact-check"))
                .getMessage().contains("Ambiguous"));
        Files.write(resource("bad"), new byte[]{(byte) 0xff});
        assertThrows(IllegalArgumentException.class, () -> load("bad"));
    }

    @Test void malformedHeadersDoNotExposeBodyOrFieldValues() throws Exception {
        for (var fields : List.of("name: other\ndescription: d", "name: audit", "name: audit\ndescription: ",
                "name: audit\nname: audit\ndescription: d", "name: audit\ndescription: d\nother: private",
                "name: audit\ndescription: {key: private}", "name: audit\ndescription: d\n  nested: private",
                "name: audit\ndescription: d\nrequires-tools: search",
                "name: audit\ndescription: d\nrequires-tools: [a, a]",
                "name: audit\ndescription: d\nrequires-tools: [a,]")) {
            Files.writeString(resource("audit"), "---\n" + fields + "\n---\nprivate");
            var error = assertThrows(IllegalArgumentException.class, () -> load("audit"));
            assertTrue(error.getMessage().contains("skills/audit/SKILL.md"));
            for (Throwable t = error; t != null; t = t.getCause()) assertFalse(t.toString().contains("private"));
        }
    }
}
