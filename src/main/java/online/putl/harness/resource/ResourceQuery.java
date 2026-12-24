package online.putl.harness.resource;

import java.util.Objects;
import java.util.Optional;

/** A provider defines the meaning of the query, including whether an empty query is valid. */
public record ResourceQuery(String text, int limit, Optional<String> cursor) {
    public static final int MAX_LIMIT = 100;

    public ResourceQuery {
        Objects.requireNonNull(text);
        if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("Invalid page size");
        if (cursor.map(String::isBlank).orElse(false)) throw new IllegalArgumentException("Empty cursor");
    }

    public ResourceQuery(String text, int limit) {
        this(text, limit, Optional.empty());
    }
}
