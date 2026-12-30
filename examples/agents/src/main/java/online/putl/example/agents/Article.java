package online.putl.example.agents;

import java.util.OptionalInt;

/** One in-memory draft. The service supplies the authenticated user, never a model argument. */
final class Article {
    record Snapshot(int version, String text) {}

    record Access(Article article, String user, Snapshot original) {
        String target() { return article.id + "/" + original.version(); }
        boolean current() { return article.current(user, original); }
        boolean sendable() { return current() && article.sharing; }
        boolean editable() { return current() && article.editing; }
    }

    record Selection(Access draft, int start, int end, String text) {
        Selection {
            var body = draft.original().text();
            if (text.isBlank() || start < 0 || end > body.length() || start >= end
                    || !body.substring(start, end).equals(text)) {
                throw new IllegalArgumentException("Invalid selection");
            }
        }
    }

    private final String id;
    private final String owner;
    private Snapshot current;
    volatile boolean sharing = true;
    private volatile boolean editing = true;

    Article(String id, String owner, String text) {
        this.id = id;
        this.owner = owner;
        this.current = new Snapshot(1, text);
    }

    synchronized Access open(String user) {
        if (!owner.equals(user)) throw new SecurityException("Draft unavailable");
        return new Access(this, user, current);
    }

    private synchronized boolean current(String user, Snapshot snapshot) {
        return owner.equals(user) && current == snapshot;
    }

    synchronized void revokeEditing() { editing = false; }

    synchronized Selection select(String user, int version, int start, int end, String text) {
        var access = open(user);
        if (version != current.version() || !editing) throw new IllegalStateException("Select text again");
        return new Selection(access, start, end, text);
    }

    synchronized OptionalInt apply(String user, Selection selection, String replacement) {
        var access = selection.draft();
        if (access.article() != this || !access.user().equals(user) || !access.editable()
                || replacement.isBlank()) return OptionalInt.empty();
        var body = current.text();
        if (!body.substring(selection.start(), selection.end()).equals(selection.text())) return OptionalInt.empty();
        current = new Snapshot(current.version() + 1,
                body.substring(0, selection.start()) + replacement + body.substring(selection.end()));
        return OptionalInt.of(current.version());
    }
}
