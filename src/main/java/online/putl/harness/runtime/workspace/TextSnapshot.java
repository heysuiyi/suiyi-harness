package online.putl.harness.runtime.workspace;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Frozen virtual resources, independent of the host file system. Rule references are
 * untrusted metadata, never instructions. Paths and rule names are case sensitive.
 */
public final class TextSnapshot {
    public enum Status { FOUND, PARTIAL, MISSING, CHANGED }
    public record Reference(String path, String scope, String version) {}
    public record Read(Status status, String path, String version, Excerpt excerpt, List<Reference> rules) {
        public Read {
            rules = List.copyOf(rules);
        }
    }

    /** One page of a resource, without references to other paths. A final page may still be PARTIAL. */
    public record Page(Status status, String version, Excerpt excerpt, boolean hasMore) {}

    /** Half-open offsets in UTF-16 code units. */
    public record Excerpt(int start, int end, String text) {
        public static Excerpt slice(String text, Integer from, Integer to, int limit) {
            int start = from == null ? 0 : from;
            int requestedEnd = to == null ? text.length() : to;
            if (limit < 1 || start < 0 || requestedEnd < start || requestedEnd > text.length()
                    || splitsPair(text, start) || splitsPair(text, requestedEnd)) {
                throw new IllegalArgumentException("Invalid UTF-16 range or limit");
            }
            int end = start + Math.min(requestedEnd - start, limit);
            if (splitsPair(text, end)) end--;
            return new Excerpt(start, end, text.substring(start, end));
        }

        private static boolean splitsPair(String text, int offset) {
            return offset > 0 && offset < text.length()
                    && Character.isSurrogatePair(text.charAt(offset - 1), text.charAt(offset));
        }
    }

    private final Map<String, String> files;
    private final List<String> ruleNames;
    private final Map<String, String> versions = new ConcurrentHashMap<>();

    public TextSnapshot(Map<String, String> files, List<String> ruleNames) {
        this.files = Map.copyOf(files);
        this.files.keySet().forEach(TextSnapshot::requirePath);
        this.ruleNames = List.copyOf(ruleNames);
        var unique = new HashSet<String>();
        for (String name : this.ruleNames) {
            if (requirePath(name).contains("/") || !unique.add(name)) {
                throw new IllegalArgumentException("Expected unique rule file names");
            }
        }
    }

    public List<String> paths() {
        return files.keySet().stream().sorted().toList();
    }

    /** Check a host-attested resource reference without extracting its contents. */
    public boolean hasVersion(String path, String expectedVersion) {
        return files.containsKey(path) && version(path).equals(expectedVersion);
    }

    /** A stale version never returns text or applicable references. */
    public Read read(String path, String expectedVersion, Integer from, Integer to, int limit) {
        var page = select(path, expectedVersion, from, to, limit);
        return new Read(page.status(), path, page.version(), page.excerpt(),
                page.excerpt() == null ? List.of() : scopedRules(path));
    }

    /** Start at zero or pin a version. Two UTF-16 units guarantee room for a full code point. */
    public Page readPage(String path, String expectedVersion, int start, int limit) {
        if (start < 0 || limit < 2) throw new IllegalArgumentException("Invalid page offset or limit");
        if (start > 0 && (expectedVersion == null || expectedVersion.isBlank())) {
            throw new IllegalArgumentException("Continuation requires a version");
        }
        return select(path, expectedVersion, start, null, limit);
    }

    private Page select(String path, String expectedVersion, Integer from, Integer to, int limit) {
        String text = files.get(requirePath(path));
        if (text == null) return new Page(Status.MISSING, null, null, false);
        String version = version(path);
        if (expectedVersion != null && !version.equals(expectedVersion)) {
            return new Page(Status.CHANGED, version, null, false);
        }
        var excerpt = Excerpt.slice(text, from, to, limit);
        var status = excerpt.start() == 0 && excerpt.end() == text.length() ? Status.FOUND : Status.PARTIAL;
        return new Page(status, version, excerpt, excerpt.end() < text.length());
    }

    public static String requirePath(String path) {
        if (path == null || path.isBlank() || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0
                || path.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Expected a relative resource path");
        }
        for (String part : path.split("/", -1)) {
            if (part.isBlank() || ".".equals(part) || "..".equals(part)) {
                throw new IllegalArgumentException("Invalid resource path segment");
            }
        }
        return path;
    }

    private List<Reference> scopedRules(String path) {
        var rules = new ArrayList<Reference>();
        int boundary = path.lastIndexOf('/');
        while (true) {
            String prefix = path.substring(0, boundary + 1);
            for (String name : ruleNames) {
                String candidate = prefix + name;
                if (!candidate.equals(path) && files.containsKey(candidate)) {
                    rules.add(new Reference(candidate, prefix, version(candidate)));
                }
            }
            if (boundary < 0) return rules;
            boundary = path.lastIndexOf('/', boundary - 1);
        }
    }

    private String version(String path) {
        return versions.computeIfAbsent(path, key -> {
            try {
                var digest = MessageDigest.getInstance("SHA-256");
                return "sha256:" + HexFormat.of().formatHex(hashText(files.get(key), digest));
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        });
    }

    /** Strict UTF-8 prevents unpaired surrogates and literal replacement bytes sharing a version. */
    private static byte[] hashText(String text, MessageDigest digest) {
        var encoder = StandardCharsets.UTF_8.newEncoder();
        try {
            if (text.length() <= 8192) {
                digest.update(encoder.encode(CharBuffer.wrap(text)));
            } else {
                // Retain a trailing high surrogate across chunks without buffering the entire resource.
                var sink = new DigestOutputStream(OutputStream.nullOutputStream(), digest);
                try (var writer = new OutputStreamWriter(sink, encoder)) {
                    new StringReader(text).transferTo(writer);
                }
            }
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("Invalid Unicode in text resource", malformed);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        return digest.digest();
    }
}
