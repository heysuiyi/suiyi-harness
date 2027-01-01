package online.putl.harness.model;

import java.io.IOException;
import java.util.OptionalInt;

/** Public diagnostics for the bundled HTTP adapters. Raw requests, bodies and credentials are omitted. */
public final class ModelTransportException extends IOException {
    private static final long serialVersionUID = 1L;

    public enum Kind { HTTP, TIMEOUT, CONNECTION, PROTOCOL, CONFIGURATION }

    private final Kind kind;
    private final int status;

    public ModelTransportException(Kind kind) {
        super("Model transport failure: " + kind);
        this.kind = kind;
        status = 0;
    }

    public ModelTransportException(int status) {
        super("Model provider returned HTTP " + status);
        kind = Kind.HTTP;
        this.status = status;
    }

    public Kind kind() { return kind; }
    public OptionalInt status() { return kind == Kind.HTTP ? OptionalInt.of(status) : OptionalInt.empty(); }
}
