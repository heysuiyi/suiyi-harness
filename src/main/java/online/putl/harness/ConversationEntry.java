package online.putl.harness;

import online.putl.harness.model.content.JsonObject;
import online.putl.harness.model.message.Message;
import online.putl.harness.model.message.UserMessage;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** A permanent node in the conversation tree. The parent link is independent of physical log order. */
public record ConversationEntry(String id, Optional<String> parentId, Instant timestamp, Content content) {
    public ConversationEntry {
        if (id.isBlank() || parentId.map(String::isBlank).orElse(false)) {
            throw new IllegalArgumentException("Missing entry identity");
        }
        Objects.requireNonNull(timestamp);
        Objects.requireNonNull(content);
    }

    public sealed interface Content permits MessageEntry, Custom, Compaction {}

    /** Additional user input inside a running task is distinct from a new submission. */
    public enum Boundary { NORMAL, INDEPENDENT, SUPPLEMENT }

    /** A branch keeps the same prompt semantics as its source. */
    public record MessageEntry(Message message, Boundary boundary) implements Content {
        public MessageEntry {
            Objects.requireNonNull(message);
            Objects.requireNonNull(boundary);
            if (boundary != Boundary.NORMAL && !(message instanceof UserMessage)) {
                throw new IllegalArgumentException("Expected a prompt");
            }
        }

        public MessageEntry(Message message) { this(message, Boundary.NORMAL); }
        public boolean independent() { return boundary == Boundary.INDEPENDENT; }
    }

    /** Private application metadata. The harness never treats this as a model instruction. */
    public record Custom(String type, JsonObject data) implements Content {
        public Custom {
            if (type.isBlank()) throw new IllegalArgumentException("Missing custom entry type");
            Objects.requireNonNull(data);
        }
        @Override public String toString() { return "Custom[redacted]"; }
    }

    /** Replaces a prefix in the projection only. Empty means retain only messages after this node. */
    public record Compaction(String summary, Optional<String> firstKeptEntryId) implements Content {
        public Compaction {
            if (summary.isBlank() || firstKeptEntryId.map(String::isBlank).orElse(false)) {
                throw new IllegalArgumentException("Invalid compaction");
            }
        }
        @Override public String toString() { return "Compaction[redacted]"; }
    }

    @Override public String toString() { return "ConversationEntry[id=" + id + "]"; }
}
