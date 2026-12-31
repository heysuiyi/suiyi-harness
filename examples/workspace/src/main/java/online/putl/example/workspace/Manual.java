package online.putl.example.workspace;

import online.putl.harness.resource.*;

import java.io.IOException;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** A read-only edition of the manual. Only the files packaged in this example are available. */
final class Manual implements Discoverable {
    static final String SPACE = "suiyi-harness";
    static final String PROVIDER = "manual";
    static final List<String> FILES = List.of("design-0.3.0.md", "design-0.3.1.md", "design-0.4.0.md",
            "workspace.md", "loop.md", "README.md");

    record Reader(Set<String> files) {
        Reader { files = Set.copyOf(files); }
    }

    record Section(String key, String file, int line, String title, String edition, String text) {
        ResourceRef ref() {
            return new ResourceRef(SPACE, new ResourceId(PROVIDER, file), Optional.of(edition),
                    Optional.of(new Selector("line", Integer.toString(line))));
        }

        Resource describe(boolean compact) {
            return new Resource(ref(), new ResourceDescriptor("section", title, compact ? "" : file));
        }

        String excerpt() {
            var paragraphs = new ArrayList<String>();
            boolean code = false;
            for (String s : text.lines().toList()) {
                if (s.startsWith("```")) { code = !code; continue; }
                if (code || s.isBlank() || s.startsWith("#") || s.startsWith("|")) continue;
                paragraphs.add(s);
                if (paragraphs.size() == 2) break;
            }
            String value = paragraphs.isEmpty() ? text : String.join("\n\n", paragraphs);
            return value.codePointCount(0, value.length()) <= 420 ? value
                    : value.substring(0, value.offsetByCodePoints(0, 420)) + "…";
        }
    }

    private final Map<String, Section> byKey = new LinkedHashMap<>();
    private final Map<ResourceRef, Section> byLocation = new HashMap<>();

    private static ResourceRef location(ResourceRef ref) {
        return new ResourceRef(ref.workspaceId(), ref.id(), Optional.empty(), ref.selector());
    }

    static Manual load() throws IOException {
        var documents = new LinkedHashMap<String, String>();
        for (var file : FILES) {
            try (var stream = Manual.class.getResourceAsStream("/docs/" + file)) {
                if (stream == null) throw new IOException("Missing packaged document " + file);
                documents.put(file, new String(stream.readAllBytes(), UTF_8));
            }
        }
        return new Manual(documents);
    }

    Manual(Map<String, String> documents) {
        for (var document : documents.entrySet()) {
            String file = document.getKey();
            String text = document.getValue();
            String edition = UUID.nameUUIDFromBytes(text.getBytes(UTF_8)).toString();
            var lines = text.lines().toList();
            int start = -1;
            boolean code = false;
            for (int i = 0; i <= lines.size(); i++) {
                if (i < lines.size()) {
                    String line = lines.get(i);
                    if (line.startsWith("```")) code = !code;
                    if (code || !line.startsWith("## ")) continue;
                }
                if (start >= 0) {
                    String body = String.join("\n", lines.subList(start + 1, i)).strip();
                    String title = lines.get(start).substring(3).replaceFirst("^\\d+\\.?\\s+", "").strip();
                    if (!body.isBlank() && !title.isBlank()) {
                        var section = new Section(UUID.randomUUID().toString(), file, start + 1, title, edition, body);
                        byKey.put(section.key(), section);
                        byLocation.put(location(section.ref()), section);
                    }
                }
                start = i;
            }
        }
    }

    private boolean allowed(ResourceAccess access, Section section) {
        return SPACE.equals(access.workspaceId()) && access.scope(Reader.class).files().contains(section.file())
                && access.role().map(role -> role.id().equals("reader")).orElse(true);
    }

    private Optional<Section> find(ResourceAccess access, ResourceRef ref) {
        var section = byLocation.get(location(ref));
        if (section == null || !allowed(access, section)) return Optional.empty();
        if (!ref.revision().orElse(section.edition()).equals(section.edition())) {
            throw new ResourceConflictException();
        }
        return Optional.of(section);
    }

    @Override public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
        return find(access, ref).map(section -> section.describe(false));
    }

    @Override public ResourcePage discover(ResourceAccess access, ResourceQuery query) {
        if (query.cursor().isPresent()) throw new IllegalArgumentException("Single page catalog");
        String term = query.text().strip().toLowerCase(Locale.ROOT);
        var matches = byKey.values().stream().filter(s -> allowed(access, s))
                .filter(s -> s.title().toLowerCase(Locale.ROOT).contains(term))
                .limit(query.limit() + 1L).map(s -> s.describe(true)).toList();
        if (matches.size() > query.limit()) throw new IllegalArgumentException("Narrow the search");
        return new ResourcePage(matches, Optional.empty());
    }

    List<Section> permitted(UserResources ui, List<String> keys) {
        var refs = keys.stream().map(key -> Optional.ofNullable(byKey.get(key))
                .orElseThrow(SecurityException::new).ref()).toList();
        return open(ui, refs);
    }

    List<Section> open(UserResources ui, List<ResourceRef> refs) {
        var authorized = ui.resolveAll(refs);
        if (!authorized.keySet().containsAll(refs)) throw new SecurityException();
        return refs.stream().map(ref -> exact(authorized.get(ref).ref())).toList();
    }

    Section read(ResourceCall call) {
        return find(call.access(), call.ref()).orElseThrow(SecurityException::new);
    }

    private Section exact(ResourceRef ref) {
        return Optional.ofNullable(byLocation.get(location(ref))).filter(s -> ref.equals(s.ref()))
                .orElseThrow(ResourceConflictException::new);
    }
}
