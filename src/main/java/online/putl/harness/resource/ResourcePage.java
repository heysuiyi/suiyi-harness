package online.putl.harness.resource;

import java.util.List;
import java.util.Optional;

public record ResourcePage(List<Resource> items, Optional<String> nextCursor) {
    public ResourcePage {
        items = List.copyOf(items);
        if (nextCursor.map(String::isBlank).orElse(false)) throw new IllegalArgumentException("Empty cursor");
    }
}
