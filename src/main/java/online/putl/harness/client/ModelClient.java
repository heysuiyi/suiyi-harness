package online.putl.harness.client;

/** Implement with a gateway adapter. Each request is self-contained. */
@FunctionalInterface
public interface ModelClient {
    Decision decide(ModelRequest request);
}
