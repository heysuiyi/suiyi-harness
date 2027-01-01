package online.putl.harness.model;

/** A routing choice, never credentials or a connection. */
public record ModelRef(String provider, String model) {
    public ModelRef {
        if (provider.isBlank() || model.isBlank()) throw new IllegalArgumentException("Missing provider or model");
    }
}
