package online.putl.harness.v2.resources;

import online.putl.harness.ContextAssembler;
import online.putl.harness.ContextAssembler.Block;
import online.putl.harness.Role;
import online.putl.harness.runtime.workspace.TextSnapshot;
import online.putl.harness.v2.Workspace;
import online.putl.harness.v2.WorkspaceContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.BiPredicate;

/** Opt-in directory conventions for immutable text snapshots. Only the host can trust a rule source. */
public final class SnapshotResources {
    private SnapshotResources() {}

    /** Include complete, explicitly trusted rules from the root through the current directory. */
    public static Workspace.Resource instructions(String file, int maxLength, BiPredicate<Role, String> trusted) {
        validate(file, maxLength, trusted);
        return new Workspace.Resource("instructions/" + file, context -> {
            var files = context.get(TextSnapshot.class);
            context.contribute(view -> {
                for (String directory : directories(context, files, view.role())) {
                    String path = directory + file;
                    if (!trusted.test(view.role(), path)) continue;
                    var page = files.readPage(path, null, 0, maxLength);
                    if (page.status() == TextSnapshot.Status.MISSING) continue;
                    if (page.hasMore()) throw new ContextAssembler.BudgetExceeded("@rule/" + path);
                    if (!page.excerpt().text().isBlank()) view.instruction(path, page.excerpt().text());
                }
            });
        }, TextSnapshot.class);
    }

    /** Index direct Markdown children of each skill folder once. Expose only a bounded first line as data. */
    public static Workspace.Resource skillSummaries(String folder, int maxLength, BiPredicate<Role, String> allowed) {
        validate(folder, maxLength, allowed);
        return new Workspace.Resource("skills/" + folder, context -> {
            var files = context.get(TextSnapshot.class);
            var byDirectory = new HashMap<String, List<String>>();
            for (var path : files.paths()) {
                int slash = path.lastIndexOf('/');
                if (slash < 0 || !path.endsWith(".md")) continue;
                String directory = path.substring(0, slash);
                if (!directory.equals(folder) && !directory.endsWith("/" + folder)) continue;
                String parent = directory.substring(0, directory.length() - folder.length());
                byDirectory.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(path);
            }
            context.data((artifacts, role, task) -> {
                var summaries = new ArrayList<Block>();
                for (String directory : directories(context, files, role)) {
                    for (String path : byDirectory.getOrDefault(directory, List.of())) {
                        if (!allowed.test(role, path)) continue;
                        var page = files.readPage(path, null, 0, maxLength);
                        page.excerpt().text().lines().findFirst().filter(line -> !line.isBlank())
                                .ifPresent(line -> summaries.add(Block.data("skill/" + path, line, 1, false)));
                    }
                }
                return summaries;
            });
        }, TextSnapshot.class);
    }

    private static List<String> directories(WorkspaceContext context, TextSnapshot files, Role role) {
        var path = context.reads(role).latest()
                .filter(span -> span.representation().equals("text") && files.hasVersion(span.resource(), span.version()))
                .map(span -> span.resource()).orElse("");
        var directories = new ArrayList<String>();
        directories.add("");
        for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
            directories.add(path.substring(0, i + 1));
        }
        return directories;
    }

    private static void validate(String name, int maxLength, BiPredicate<Role, String> allowed) {
        if (TextSnapshot.requirePath(name).contains("/")) throw new IllegalArgumentException("Expected one name");
        if (maxLength < 2) throw new IllegalArgumentException("Length must fit a Unicode code point");
        Objects.requireNonNull(allowed);
    }
}
