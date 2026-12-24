package online.putl.harness.resource;

/** Opaque to the harness. Only the provider interprets and validates the selected part. */
public record Selector(String kind, String value) {
    public Selector {
        if (kind.isBlank() || value.isBlank()) throw new IllegalArgumentException("Empty resource selector");
    }
}
