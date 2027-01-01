package online.putl.harness;

import online.putl.harness.ConversationLog.Commit;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.file.StandardOpenOption.*;

/** One append-only log and one stable lock file. Readers never contend with a live model call. */
final class JsonlConversationStore implements ConversationStore {
    // On some platforms closing any descriptor for a file releases all that process's locks on it.
    private static final Set<Path> WRITERS = ConcurrentHashMap.newKeySet();
    private final Path path;
    private Lease active;
    private Cache cache;

    private record Stamp(Object key, FileTime created, FileTime modified, long size) {}
    private record Cache(Stamp stamp, ConversationLog log) {}

    JsonlConversationStore(Path path) {
        this.path = path.toAbsolutePath().normalize();
        if (this.path.getFileName() == null) throw new IllegalArgumentException("Expected a log file path");
    }

    @Override public synchronized Snapshot load() {
        if (active != null) return active.log.snapshot();
        try (var file = FileChannel.open(path, READ, LinkOption.NOFOLLOW_LINKS)) {
            return read(file, false).snapshot();
        } catch (NoSuchFileException empty) {
            cache = null;
            return Snapshot.empty();
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot read conversation", failure);
        }
    }

    @Override public synchronized Writer acquire() {
        if (active != null) throw busy();
        try {
            var directory = Files.createDirectories(path.getParent()).toRealPath();
            var lock = directory.resolve(path.getFileName() + ".lock");
            if (!WRITERS.add(lock)) throw busy();
            try {
                active = open(lock);
                return active;
            } catch (IOException | RuntimeException | Error failure) {
                WRITERS.remove(lock);
                throw failure;
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot open conversation", failure);
        }
    }

    private static IllegalStateException busy() { return new IllegalStateException("Conversation is busy"); }

    private Stamp stamp() throws IOException {
        var info = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!info.isRegularFile()) throw new IOException("Expected a regular log file");
        return new Stamp(info.fileKey(), info.creationTime(), info.lastModifiedTime(), info.size());
    }

    /** Reuse only an unchanged, fully committed file. A different writer always changes its size. */
    private ConversationLog read(FileChannel file, boolean repair) throws IOException {
        var current = stamp();
        if (cache != null && current.equals(cache.stamp())) {
            file.position(current.size());
            return cache.log();
        }
        cache = null;
        var log = replay(file, repair);
        // Never associate a partial read with a complete file or with the next writer's bytes.
        if (file.position() == current.size() && current.equals(stamp())) cache = new Cache(current, log);
        return log;
    }

    private Lease open(Path lock) throws IOException {
        var guard = FileChannel.open(lock, CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            try {
                if (guard.tryLock() == null) throw busy();
            } catch (OverlappingFileLockException overlap) {
                throw busy();
            }
            var file = FileChannel.open(path, CREATE, READ, WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                return new Lease(lock, guard, file, read(file, true));
            } catch (Throwable failure) {
                file.close();
                throw failure;
            }
        } catch (Throwable failure) {
            guard.close();
            throw failure;
        }
    }

    /** A final unterminated frame is an interrupted append. Never skip a malformed committed frame. */
    private static ConversationLog replay(FileChannel file, boolean repair) throws IOException {
        var log = new ConversationLog();
        var line = new ByteArrayOutputStream();
        var buffer = ByteBuffer.allocate(16 * 1024);
        long limit = file.size();
        long committed = 0;
        long lineNumber = 0;
        while (file.position() < limit) {
            buffer.clear().limit((int) Math.min(buffer.capacity(), limit - file.position()));
            int n = file.read(buffer);
            if (n < 0) break;
            int from = 0;
            for (int i = 0; i < n; i++) {
                if (buffer.get(i) != '\n') continue;
                line.write(buffer.array(), from, i - from);
                lineNumber++;
                try {
                    log.apply(ConversationCodec.decode(line.toByteArray()));
                } catch (IOException | RuntimeException invalid) {
                    // Parser exceptions may contain raw provider messages or private tool inputs.
                    throw new IllegalStateException("Invalid conversation log at line " + lineNumber);
                }
                committed += line.size() + 1L;
                line.reset();
                from = i + 1;
            }
            line.write(buffer.array(), from, n - from);
        }
        if (committed < limit) {
            if (repair) {
                file.truncate(committed);
                file.force(true);
            }
            file.position(committed);
        }
        return log;
    }

    private final class Lease implements Writer {
        private final Path lock;
        private final FileChannel guard;
        private final FileChannel file;
        private final ConversationLog log;
        private boolean failed;

        private Lease(Path lock, FileChannel guard, FileChannel file, ConversationLog log) {
            this.lock = lock;
            this.guard = guard;
            this.file = file;
            this.log = log;
        }

        @Override public void commit(long expectedVersion, Change change) {
            synchronized (JsonlConversationStore.this) {
                if (active != this || failed) throw new IllegalStateException("Writer is closed");
                log.apply(log.prepare(expectedVersion, change), this::persist);
            }
        }

        private void persist(Commit commit) {
            cache = null;
            try {
                var frame = ByteBuffer.wrap(ConversationCodec.encode(commit));
                while (frame.hasRemaining()) file.write(frame);
                var newline = ByteBuffer.wrap(new byte[] {'\n'});
                while (newline.hasRemaining()) file.write(newline);
                file.force(true);
            } catch (IOException failure) {
                failed = true;
                throw new UncheckedIOException("Cannot persist conversation", failure);
            }
        }

        @Override public void close() {
            synchronized (JsonlConversationStore.this) {
                if (active != this) return;
                active = null;
                try (guard) {
                    file.close();
                    // Windows may defer updating the modification time until the write handle closes.
                    if (!failed) cache = new Cache(stamp(), log);
                } catch (IOException failure) {
                    throw new UncheckedIOException("Cannot close conversation", failure);
                } finally {
                    WRITERS.remove(lock);
                }
            }
        }
    }
}
