package online.putl.harness.runtime.workspace;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static online.putl.harness.runtime.workspace.TextSnapshot.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class TextSnapshotTest {
    @Test void pagedAndFullReadsUseTheSameUtf8DigestAcrossChunkBoundaries() throws NoSuchAlgorithmException {
        String text = "a".repeat(8191) + "🌍" + "字".repeat(8192);
        String version = "sha256:" + HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        var snapshot = new TextSnapshot(Map.of("input", text), List.of());
        var page = snapshot.readPage("input", version, 0, 2);
        assertEquals(PARTIAL, page.status());
        assertEquals(version, page.version());
        assertEquals(FOUND, snapshot.read("input", version, null, null, text.length()).status());
    }

    @Test void malformedTextCannotContinueAPageWithTheVersionOfALiteralQuestionMark() {
        for (String padding : List.of("", "x".repeat(8192))) {
            var valid = new TextSnapshot(Map.of("input", "ab?c" + padding), List.of());
            String version = valid.readPage("input", null, 0, 2).version();
            for (String invalid : List.of("ab\uD800c" + padding, "ab\uDC00c" + padding, padding + "ab\uD800")) {
                var malformed = new TextSnapshot(Map.of("input", invalid), List.of());
                assertThrows(IllegalArgumentException.class, () -> malformed.readPage("input", null, 0, 2));
                assertThrows(IllegalArgumentException.class, () -> malformed.readPage("input", version, 2, 2));
                assertThrows(IllegalArgumentException.class, () -> malformed.read("input", null, null, null, 4));
            }
        }
    }

    @Test void frozenVirtualPathsNeverFallBackToLocalFilesAndChangesHideEvidence() {
        var files = new HashMap<>(Map.of("notes", "abc", "RULES", "rules"));
        var snapshot = new TextSnapshot(files, List.of("RULES"));
        files.put("notes", "changed");
        assertEquals(List.of("RULES", "notes"), snapshot.paths());
        assertEquals(MISSING, snapshot.read("pom.xml", null, null, null, 20).status());
        var changed = snapshot.read("notes", "old", null, null, 20);
        assertEquals(CHANGED, changed.status());
        assertNull(changed.excerpt());
        assertTrue(changed.rules().isEmpty());
        assertEquals("sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", changed.version());
        var pinned = snapshot.read("notes", changed.version(), null, null, 20);
        assertEquals(FOUND, pinned.status());
        assertEquals("abc", pinned.excerpt().text());
    }

    @Test void returnsOnlyReferencesNearestFirstExcludingSelf() {
        var snapshot = new TextSnapshot(Map.of("policy", "base", "other/policy", "ignore",
                "a/policy", "local", "a/extra", "extra", "a/b/note", "note"), List.of("policy", "extra"));
        var refs = snapshot.read("a/b/note", null, null, null, 8).rules();
        assertEquals(List.of("a/policy", "a/extra", "policy"), refs.stream().map(TextSnapshot.Reference::path).toList());
        var parent = snapshot.read("a/policy", refs.get(0).version(), null, null, 8);
        assertEquals(refs.subList(1, 3), parent.rules());
    }

    @Test void supportsContinuationAtSafeBoundariesAndRejectsSplitSurrogates() {
        var snapshot = new TextSnapshot(Map.of("log", "a🌍b"), List.of());
        var first = snapshot.read("log", null, null, null, 2);
        assertEquals(PARTIAL, first.status());
        assertEquals(1, first.excerpt().end());
        var next = snapshot.read("log", first.version(), first.excerpt().end(), 4, Integer.MAX_VALUE);
        assertEquals("🌍b", next.excerpt().text());
        assertThrows(IllegalArgumentException.class, () -> snapshot.read("log", null, 2, 4, 2));
        assertThrows(IllegalArgumentException.class, () -> snapshot.read("log", null, 0, 2, 2));
        assertThrows(IllegalArgumentException.class, () -> snapshot.read("log", null, 0, 5, 2));
    }

    @Test void rejectsAmbiguousNamesAtBothBoundaries() {
        for (var path : List.of("/x", "../x", "x/.", "x//y", "x:y", "a\\b", "x\ny")) {
            assertThrows(IllegalArgumentException.class, () -> new TextSnapshot(Map.of(path, ""), List.of()));
            assertThrows(IllegalArgumentException.class, () ->
                    new TextSnapshot(Map.of(), List.of()).read(path, null, null, null, 1));
        }
        assertThrows(IllegalArgumentException.class, () -> new TextSnapshot(Map.of(), List.of("a/rule")));
    }
}
