package online.putl.example.agents;

/** One in-memory draft. The service supplies the authenticated user, never a model argument. */
final class Article {
    record Snapshot(int version, String text) {}

    record Access(Article article, String user, Snapshot original) {
        String target() { return article.id + "/" + original.version(); }
        boolean current() { return article.current(user, original); }
        boolean sendable() { return current() && article.sharing; }
    }

    private final String id;
    private final String owner;
    private Snapshot current;
    volatile boolean sharing = true;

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
}
