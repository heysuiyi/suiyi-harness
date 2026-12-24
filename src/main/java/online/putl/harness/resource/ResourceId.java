package online.putl.harness.resource;

/** Stable provider-local identity. Display names and locations may change independently. */
public record ResourceId(String provider, String key) {
    public ResourceId {
        if (provider.isBlank() || key.isBlank()) throw new IllegalArgumentException("Empty resource identity");
    }
}
