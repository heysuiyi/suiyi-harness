package online.putl.harness.runtime.tool;

import online.putl.harness.runtime.workspace.TextSnapshot;

import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Optional read-only tool for bounded, version-pinned access to host snapshots. */
public final class SnapshotReader {
    private SnapshotReader() {}

    /** The registry authorizes each call before the handler obtains the current snapshot. */
    public static Tool tool(String name, Supplier<TextSnapshot> current,
                            Predicate<Tool.Invocation> authorize, int pageSize) {
        Objects.requireNonNull(current);
        if (pageSize < 2) throw new IllegalArgumentException("Page size must fit a Unicode code point");
        var spec = new Tool.Spec(name, "Read a text page. Continue with version and next until next=EOF.", Map.of(
                "path", "Relative resource path",
                "version", "Returned content version, or empty for the first page",
                "start", "UTF-16 offset, initially 0"));
        return new Tool(spec, authorize, invocation -> {
            var args = invocation.call().arguments();
            String path = TextSnapshot.requirePath(args.get("path"));
            String version = args.get("version");
            int start = Integer.parseInt(args.get("start"));
            var page = current.get().readPage(path, version.isEmpty() ? null : version, start, pageSize);
            var excerpt = page.excerpt();
            if (excerpt == null) return page.status().name();
            String next = page.hasMore() ? Integer.toString(excerpt.end()) : "EOF";
            return page.status() + " version=" + page.version() + " start=" + excerpt.start()
                    + " end=" + excerpt.end() + " next=" + next + "\n" + excerpt.text();
        });
    }
}
